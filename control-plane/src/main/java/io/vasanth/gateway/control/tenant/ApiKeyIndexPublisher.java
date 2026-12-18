package io.vasanth.gateway.control.tenant;

import java.time.Duration;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Publishes API key digests into the Redis index the gateway authenticates against.
 *
 * <h2>The gap this closes</h2>
 *
 * <p>{@code RedisApiKeyRegistry} resolves a presented key by looking up
 * {@code apikey:<sha256>} in Redis. Nothing wrote that key, so the only credentials that
 * ever worked were the static bootstrap entries in the gateway's own configuration - which
 * the gateway logs a warning about and which must not exist in a deployed environment. The
 * control plane could create a tenant in Postgres that was unable to make a single request.
 *
 * <h2>Why a TTL of a day, when the quota index uses four minutes</h2>
 *
 * <p>The two have opposite failure modes and therefore opposite margins.
 *
 * <p>A missing quota key degrades to a configured default, so a short TTL is safe and makes
 * deletion self-healing. A missing <em>key</em> digest fails authentication outright, and
 * authentication fails closed - so an expired entry is a total outage for that tenant. A
 * day gives 1,440 consecutive reconcile failures of headroom, while still lapsing a
 * digest that somehow escaped its explicit deletion.
 *
 * <p>The primary revocation path is therefore {@link #revoke(String)}, deleting the entry
 * directly, with the reconcile as a backstop rather than the mechanism.
 *
 * <h2>Why reconcile at all</h2>
 *
 * <p>Redis here has no persistence and an LRU eviction policy, so entries disappear on a
 * restart, a failover or memory pressure. Without a reconcile, every tenant provisioned
 * before the last Redis restart would silently stop being able to authenticate, and the
 * database would still say they were active.
 */
@Component
public class ApiKeyIndexPublisher {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyIndexPublisher.class);

    /** Must match {@code RedisApiKeyRegistry.KEY_PREFIX}. Global, not tenant-scoped. */
    private static final String KEY_PREFIX = "apikey:";

    /** See the class javadoc: authentication fails closed, so this margin is generous. */
    static final Duration KEY_TTL = Duration.ofHours(24);

    static final Duration RECONCILE_INTERVAL = Duration.ofMinutes(1);

    /**
     * Live keys of active tenants.
     *
     * <p>Three conditions, each closing a different hole: a revoked key must stop working,
     * an expired key must stop working, and a suspended or deleted tenant's keys must all
     * stop working even though the key rows themselves are untouched.
     */
    private static final String SELECT_ACTIVE_KEYS = """
            SELECT k.key_hash, k.tenant_id
              FROM api_keys k
              JOIN tenants t ON t.tenant_id = k.tenant_id
             WHERE k.revoked_at IS NULL
               AND (k.expires_at IS NULL OR k.expires_at > now())
               AND t.status = 'ACTIVE'
            """;

    private final DatabaseClient db;
    private final ReactiveStringRedisTemplate redis;
    private final boolean reconcileEnabled;
    private final Counter published;
    private final Counter failures;

    public ApiKeyIndexPublisher(
            DatabaseClient db,
            ReactiveStringRedisTemplate redis,
            MeterRegistry meterRegistry,
            @Value("${gateway.control-plane.reconcile-enabled:true}") boolean reconcileEnabled) {
        this.db = db;
        this.redis = redis;
        this.reconcileEnabled = reconcileEnabled;
        this.published = Counter.builder("control_plane.api_key.indexed")
                .register(meterRegistry);
        // Separate from the counter above, because a reconcile that has stopped working is
        // invisible otherwise: existing entries stay valid for up to a day, and the first
        // symptom is tenants failing to authenticate long after the cause.
        this.failures = Counter.builder("control_plane.api_key.index_failures")
                .register(meterRegistry);
    }

    /**
     * Indexes one digest immediately, so a key works as soon as it is issued.
     *
     * <p>Never signals an error. A failure here does not undo a committed tenant: the
     * database is the system of record, the outbox event is the durable announcement, and
     * the reconcile below republishes within the minute. The cost of that choice is stated
     * plainly - a key may be rejected for up to a minute after being issued - and the
     * alternative was rolling back a tenant because a cache write failed.
     */
    public Mono<Void> publish(String keyHash, String tenantId) {
        return redis.opsForValue()
                .set(indexKey(keyHash), tenantId, KEY_TTL)
                .doOnSuccess(stored -> published.increment())
                .onErrorResume(error -> {
                    failures.increment();
                    log.warn("failed to index api key {} for tenant {}: {}",
                            fingerprintOf(keyHash), tenantId, error.toString());
                    return Mono.empty();
                })
                .then();
    }

    /**
     * Removes one digest from the index.
     *
     * <p>The synchronous half of revocation. The durable half is the
     * {@code API_KEY_REVOKED} event, which is what makes revocation survive a Redis
     * failure - but a credential should stop working now, not eventually, so this runs
     * first and the event is the guarantee rather than the mechanism.
     */
    public Mono<Void> revoke(String keyHash) {
        return redis.delete(indexKey(keyHash))
                .onErrorResume(error -> {
                    failures.increment();
                    // Loud, and at ERROR: a revocation that did not take effect is a
                    // security problem, not a cache miss.
                    log.error("failed to remove api key {} from the index: {}",
                            fingerprintOf(keyHash), error.toString());
                    return Mono.just(0L);
                })
                .then();
    }

    /** Republishes every live key. Never signals an error. */
    public Mono<Long> reconcile() {
        return db.sql(SELECT_ACTIVE_KEYS)
                .map((row, metadata) -> Map.entry(
                        row.get("key_hash", String.class),
                        row.get("tenant_id", String.class)))
                .all()
                .filter(entry -> entry.getKey() != null && entry.getValue() != null)
                .concatMap(entry -> publish(entry.getKey(), entry.getValue()).thenReturn(1L))
                .count()
                .doOnNext(count -> log.debug("republished {} api key digest(s)", count))
                .onErrorResume(error -> {
                    failures.increment();
                    log.warn("api key reconcile failed: {}", error.toString());
                    return Mono.just(0L);
                });
    }

    /**
     * Starts the periodic reconcile.
     *
     * <p>{@code @PostConstruct} rather than a method somebody is expected to call. Two
     * reconcilers in this project were written, tested and never started - the gauge read
     * healthy forever because nothing updated it - so the lifecycle is attached to the bean
     * rather than left to a caller.
     */
    @PostConstruct
    public Disposable start() {
        if (!reconcileEnabled) {
            log.info("api key reconcile disabled by configuration");
            return Disposables.disposed();
        }
        return Flux.interval(Duration.ZERO, RECONCILE_INTERVAL, Schedulers.boundedElastic())
                .concatMap(tick -> reconcile())
                .subscribe();
    }

    /** The key the gateway reads. Asserted on both sides; a mismatch would reject every key. */
    static String indexKey(String keyHash) {
        return KEY_PREFIX + keyHash;
    }

    /** Never log a whole digest; 16 characters identify a key without describing it. */
    private static String fingerprintOf(String keyHash) {
        return keyHash == null || keyHash.length() < 16 ? "<invalid>" : keyHash.substring(0, 16);
    }
}
