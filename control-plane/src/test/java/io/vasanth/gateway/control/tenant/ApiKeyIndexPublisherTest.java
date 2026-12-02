package io.vasanth.gateway.control.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.RowsFetchSpec;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * Indexing key digests where the gateway authenticates against them.
 *
 * <p>The key SHAPE is the assertion that matters most, and it is asserted on both sides:
 * {@code RedisApiKeyRegistry} builds {@code apikey:<sha256>}, and a mismatch here would
 * not fail anything loudly - every key would simply be rejected, which looks exactly like
 * a broken Redis rather than a disagreement about a string.
 */
class ApiKeyIndexPublisherTest {

    private static final String DIGEST =
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    private Map<String, String> written;
    private Map<String, Duration> ttls;
    private List<String> deleted;
    private SimpleMeterRegistry meters;
    private ApiKeyIndexPublisher publisher;
    private List<Map.Entry<String, String>> rows;
    private boolean redisFails;
    private boolean queryFails;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        written = new LinkedHashMap<>();
        ttls = new LinkedHashMap<>();
        deleted = new ArrayList<>();
        meters = new SimpleMeterRegistry();
        rows = List.of();
        redisFails = false;
        queryFails = false;

        ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
        ReactiveValueOperations<String, String> values = mock(ReactiveValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.set(anyString(), anyString(), any(Duration.class)))
                .thenAnswer(invocation -> {
                    if (redisFails) {
                        return Mono.error(new IllegalStateException("redis down"));
                    }
                    written.put(invocation.getArgument(0), invocation.getArgument(1));
                    ttls.put(invocation.getArgument(0), invocation.getArgument(2));
                    return Mono.just(true);
                });
        when(redis.delete(anyString())).thenAnswer(invocation -> {
            if (redisFails) {
                return Mono.error(new IllegalStateException("redis down"));
            }
            deleted.add(invocation.getArgument(0));
            return Mono.just(1L);
        });

        DatabaseClient db = mock(DatabaseClient.class);
        DatabaseClient.GenericExecuteSpec spec =
                mock(DatabaseClient.GenericExecuteSpec.class, RETURNS_SELF);
        RowsFetchSpec<Map.Entry<String, String>> fetch = mock(RowsFetchSpec.class);
        when(db.sql(anyString())).thenReturn(spec);
        when(spec.map(any(BiFunction.class))).thenReturn(fetch);
        when(fetch.all()).thenAnswer(invocation -> queryFails
                ? Flux.error(new IllegalStateException("database down"))
                : Flux.fromIterable(rows));

        // Reconcile disabled: these tests drive reconcile() directly, and a background
        // loop would race their assertions.
        publisher = new ApiKeyIndexPublisher(db, redis, meters, false);
    }

    private double counter(String name) {
        return Optional.ofNullable(meters.find(name).counter())
                .map(Counter::count)
                .orElse(0.0d);
    }

    @Test
    @DisplayName("the key shape matches what the gateway reads")
    void keyShape() {
        assertThat(ApiKeyIndexPublisher.indexKey(DIGEST)).isEqualTo("apikey:" + DIGEST);
        // Not hash-tagged, unlike the quota key: this index is global, because
        // authentication happens before the tenant is known.
        assertThat(ApiKeyIndexPublisher.indexKey(DIGEST)).doesNotContain("{");
    }

    @Test
    @DisplayName("publishing maps the digest to the tenant id")
    void publishesDigest() {
        StepVerifier.create(publisher.publish(DIGEST, "acme")).verifyComplete();

        assertThat(written).containsEntry("apikey:" + DIGEST, "acme");
        assertThat(counter("control_plane.api_key.indexed")).isEqualTo(1.0d);
    }

    @Test
    @DisplayName("the TTL is long, because authentication fails closed")
    void ttlIsGenerous() {
        StepVerifier.create(publisher.publish(DIGEST, "acme")).verifyComplete();

        assertThat(ttls.get("apikey:" + DIGEST)).isEqualTo(ApiKeyIndexPublisher.KEY_TTL);
        // A missing quota degrades to a default; a missing digest is a total outage for
        // that tenant. Hence a day of headroom rather than the quota index's four minutes.
        assertThat(ApiKeyIndexPublisher.KEY_TTL)
                .isGreaterThan(ApiKeyIndexPublisher.RECONCILE_INTERVAL.multipliedBy(60));
    }

    @Test
    @DisplayName("a Redis failure does not fail the caller, and is counted")
    void publishFailsOpen() {
        redisFails = true;

        // Provisioning has already committed by this point. Signalling an error here
        // would fail a request whose tenant exists, and the reconcile fixes it anyway.
        StepVerifier.create(publisher.publish(DIGEST, "acme")).verifyComplete();

        assertThat(written).isEmpty();
        assertThat(counter("control_plane.api_key.index_failures")).isEqualTo(1.0d);
    }

    @Test
    @DisplayName("revocation removes the entry")
    void revokeDeletes() {
        StepVerifier.create(publisher.revoke(DIGEST)).verifyComplete();

        assertThat(deleted).containsExactly("apikey:" + DIGEST);
    }

    @Test
    @DisplayName("a failed revocation completes but is counted, because it is a security event")
    void revokeFailureIsCounted() {
        redisFails = true;

        StepVerifier.create(publisher.revoke(DIGEST)).verifyComplete();

        assertThat(counter("control_plane.api_key.index_failures")).isEqualTo(1.0d);
    }

    @Test
    @DisplayName("a reconcile republishes every live key")
    void reconcilePublishesAll() {
        rows = List.of(Map.entry(DIGEST, "acme"), Map.entry("ff".repeat(32), "globex"));

        assertThat(publisher.reconcile().block(Duration.ofSeconds(5))).isEqualTo(2L);

        assertThat(written)
                .containsEntry("apikey:" + DIGEST, "acme")
                .containsEntry("apikey:" + "ff".repeat(32), "globex");
    }

    @Test
    @DisplayName("a failed query reports zero rather than signalling an error")
    void reconcileSurvivesDatabaseFailure() {
        queryFails = true;

        // The loop must keep ticking. An error signal here would terminate the interval
        // and silently stop every future reconcile.
        assertThat(publisher.reconcile().block(Duration.ofSeconds(5))).isZero();
        assertThat(counter("control_plane.api_key.index_failures")).isEqualTo(1.0d);
    }

    @Test
    @DisplayName("a disabled reconcile starts nothing")
    void disabledReconcileDoesNotRun() {
        assertThat(publisher.start().isDisposed()).isTrue();
    }
}
