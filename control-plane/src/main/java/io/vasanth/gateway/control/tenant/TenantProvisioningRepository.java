package io.vasanth.gateway.control.tenant;

import java.math.BigDecimal;

import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.reactive.TransactionalOperator;

import reactor.core.publisher.Mono;

/**
 * The three writes that create a tenant, in one transaction.
 *
 * <h2>Why the event is a database row</h2>
 *
 * <p>A tenant is useless unless the data plane learns about it, and the data plane learns
 * through Kafka. That makes this a dual write - Postgres and Kafka share no transaction -
 * and there is no ordering of the two that is safe:
 *
 * <pre>
 *   write tenant, then publish   -> publish fails: the tenant exists and nobody was told
 *   publish, then write tenant   -> write fails:   everyone was told about a tenant that
 *                                                  does not exist
 * </pre>
 *
 * <p>So the announcement is not published here at all. It is written as a row in
 * {@code control_outbox} <b>in the same transaction</b> as the tenant and its key, and
 * {@link io.vasanth.gateway.control.outbox.OutboxRelay} publishes it afterwards. The
 * reachable states collapse to one:
 *
 * <pre>
 *   "written but not yet announced"   recoverable - the relay catches up
 *   "announced but not written"       unreachable
 * </pre>
 *
 * <p>That asymmetry is the whole value of the pattern, and it is why the three inserts
 * below must not be split into separate transactions for tidiness.
 *
 * <h2>At-least-once, downstream</h2>
 *
 * <p>The relay can crash after publishing and before marking the row published, so the
 * event may arrive twice. That is accepted rather than fixed - removing it needs a
 * distributed transaction across Postgres and Kafka - and every consumer of
 * {@code gateway.tenant.v1} is required to be idempotent. Applying
 * {@code TENANT_CREATED} twice must be indistinguishable from applying it once.
 */
@Repository
public class TenantProvisioningRepository {

    private static final String INSERT_TENANT = """
            INSERT INTO tenants (
                tenant_id, display_name, status,
                quota_tokens, rate_limit_capacity, rate_limit_refill,
                semantic_cache_enabled, similarity_threshold)
            VALUES (
                :tenantId, :displayName, 'ACTIVE',
                :quotaTokens, :rateLimitCapacity, :rateLimitRefill,
                :semanticCacheEnabled, :similarityThreshold)
            """;

    private static final String INSERT_KEY = """
            INSERT INTO api_keys (key_hash, tenant_id, fingerprint, label)
            VALUES (:keyHash, :tenantId, :fingerprint, :label)
            """;

    /**
     * The outbox row.
     *
     * <p>{@code partition_key} is the tenant id, the same key every other topic in this
     * system partitions by, so a tenant's events stay ordered relative to one another.
     * Ordering across tenants is neither needed nor affordable.
     */
    private static final String INSERT_OUTBOX = """
            INSERT INTO control_outbox (
                aggregate_id, event_type, topic, partition_key, payload)
            VALUES (
                :tenantId, :eventType, :topic, :tenantId, CAST(:payload AS jsonb))
            """;

    private final DatabaseClient db;
    private final TransactionalOperator transactions;

    public TenantProvisioningRepository(DatabaseClient db, TransactionalOperator transactions) {
        this.db = db;
        this.transactions = transactions;
    }

    /**
     * Writes the tenant, its first key and the announcement atomically.
     *
     * <p>Signals {@link org.springframework.dao.DataIntegrityViolationException} when the
     * tenant id is taken, with nothing written - which is the property
     * {@code TenantProvisioningIT} asserts directly, because an outbox row surviving a
     * rolled-back tenant would announce a tenant that does not exist.
     */
    public Mono<Void> insert(NewTenant tenant) {
        return transactions.transactional(
                insertTenant(tenant)
                        .then(insertKey(tenant))
                        .then(insertOutbox(tenant))
                        .then());
    }

    private Mono<Long> insertTenant(NewTenant tenant) {
        return db.sql(INSERT_TENANT)
                .bind("tenantId", tenant.tenantId())
                .bind("displayName", tenant.displayName())
                .bind("quotaTokens", tenant.quotaTokens())
                .bind("rateLimitCapacity", tenant.rateLimitCapacity())
                .bind("rateLimitRefill", tenant.rateLimitRefill())
                .bind("semanticCacheEnabled", tenant.semanticCacheEnabled())
                .bind("similarityThreshold", tenant.similarityThreshold())
                .fetch()
                .rowsUpdated();
    }

    private Mono<Long> insertKey(NewTenant tenant) {
        return db.sql(INSERT_KEY)
                .bind("keyHash", tenant.keyHash())
                .bind("tenantId", tenant.tenantId())
                .bind("fingerprint", tenant.fingerprint())
                .bind("label", tenant.keyLabel())
                .fetch()
                .rowsUpdated();
    }

    private Mono<Long> insertOutbox(NewTenant tenant) {
        return db.sql(INSERT_OUTBOX)
                .bind("tenantId", tenant.tenantId())
                .bind("eventType", tenant.eventType())
                .bind("topic", tenant.topic())
                .bind("payload", tenant.eventPayload())
                .fetch()
                .rowsUpdated();
    }

    /**
     * One transaction's worth of input.
     *
     * <p>A record rather than eleven parameters: the call site reads as named fields, and
     * adding a column cannot silently reorder two same-typed arguments.
     *
     * @param tenantId identifier, also the outbox partition key
     * @param displayName human label
     * @param quotaTokens monthly token budget
     * @param rateLimitCapacity token-bucket capacity
     * @param rateLimitRefill token-bucket refill per second
     * @param semanticCacheEnabled whether Tier 2 may serve this tenant
     * @param similarityThreshold Tier-2 floor
     * @param keyHash SHA-256 of the issued key; the key itself is never persisted
     * @param fingerprint first 16 characters of {@code keyHash}
     * @param keyLabel optional label for the key
     * @param eventType {@code TenantEvent.Type} name
     * @param topic destination topic for the relay
     * @param eventPayload the serialised event, stored as {@code jsonb}
     */
    public record NewTenant(
            String tenantId,
            String displayName,
            long quotaTokens,
            int rateLimitCapacity,
            int rateLimitRefill,
            boolean semanticCacheEnabled,
            BigDecimal similarityThreshold,
            String keyHash,
            String fingerprint,
            String keyLabel,
            String eventType,
            String topic,
            String eventPayload) {
    }
}
