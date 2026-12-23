package io.vasanth.gateway.control.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.vasanth.gateway.common.auth.ApiKeys;
import io.vasanth.gateway.common.event.GatewayEvents;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * Provisioning against a real Postgres and a real Redis.
 *
 * <h2>The property this exists to prove</h2>
 *
 * <p>Not "a tenant can be created" - that is the easy half. It is that the tenant, its key
 * and its <b>announcement</b> are one transaction, so the system can never reach the state
 * where an event announces a tenant that does not exist. Mocks cannot test that: the
 * transaction is the thing being tested, and a mocked repository has none.
 *
 * <h2>Why it also drives Redis</h2>
 *
 * <p>Because this flow had three separate ends built and none of them connected: the
 * gateway read {@code apikey:<sha256>} that nothing wrote, read a quota key that nothing
 * wrote, and consumed a tenant topic that nothing published to. Asserting the database
 * alone would leave a provisioned tenant that still could not make a single request.
 */
@Testcontainers
@SpringBootTest(properties = {
        "gateway.kafka.bootstrap-servers=localhost:1",
        // The relay would publish the outbox row to a broker that is not there, mark it
        // failed, and leave these assertions racing its attempts column.
        "gateway.outbox.relay-enabled=false",
        // Reconcile is driven explicitly below, so a background tick cannot restore a key
        // between a deletion and an assertion.
        "gateway.control-plane.reconcile-enabled=false"
})
class TenantProvisioningIT {

    /**
     * Three minutes, not the 60-second default.
     *
     * <p>This class needs two containers, and it runs after another integration test has
     * just released a third. On a developer laptop that is already hosting a k3d cluster,
     * Postgres has taken over a minute to print "ready to accept connections" - which
     * failed the suite for no defect at all. A generous startup timeout costs nothing when
     * the machine is fast and is the difference between a real signal and noise when it
     * is not.
     */
    private static final Duration STARTUP = Duration.ofMinutes(3);

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:17-alpine")
                    .withDatabaseName("control")
                    .withUsername("test")
                    .withPassword("test")
                    .withStartupTimeout(STARTUP);

    @Container
    @SuppressWarnings("resource")
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
                    .withExposedPorts(6379)
                    .withStartupTimeout(STARTUP);

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        registry.add("spring.r2dbc.url", () -> String.format(
                "r2dbc:postgresql://%s:%d/%s",
                POSTGRES.getHost(), POSTGRES.getFirstMappedPort(), POSTGRES.getDatabaseName()));
        registry.add("spring.r2dbc.username", POSTGRES::getUsername);
        registry.add("spring.r2dbc.password", POSTGRES::getPassword);
        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", POSTGRES::getUsername);
        registry.add("spring.flyway.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", REDIS::getFirstMappedPort);
    }

    @Autowired private TenantProvisioner provisioner;
    @Autowired private ApiKeyIndexPublisher keyPublisher;
    @Autowired private DatabaseClient db;
    @Autowired private ReactiveStringRedisTemplate redis;
    @Autowired private ObjectMapper objectMapper;

    @BeforeEach
    void clean() {
        // api_keys cascades from tenants; the outbox has no foreign key, so it is cleared
        // explicitly or a previous test's rows would satisfy the assertions below.
        db.sql("DELETE FROM control_outbox").fetch().rowsUpdated().block(Duration.ofSeconds(10));
        db.sql("DELETE FROM tenants").fetch().rowsUpdated().block(Duration.ofSeconds(10));
        // flushDb, not a delete of "apikey:*" - that would delete one key literally
        // named with an asterisk and quietly leave every real entry in place.
        redis.execute(connection -> connection.serverCommands().flushDb())
                .blockLast(Duration.ofSeconds(10));
    }

    private static ProvisionTenantRequest request(String tenantId) {
        return new ProvisionTenantRequest(
                tenantId, "Acme Corp", 2_500_000L, 200, 50, true,
                new BigDecimal("0.970"), "first key");
    }

    private Long count(String sql) {
        return db.sql(sql).map(row -> row.get(0, Long.class)).one().block(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("provisioning writes the tenant, its key and the outbox row")
    void writesAllThree() {
        ProvisionedTenant tenant =
                provisioner.provision(request("acme")).block(Duration.ofSeconds(20));

        assertThat(tenant).isNotNull();
        assertThat(tenant.apiKey()).startsWith(ApiKeys.PREFIX);

        Map<String, Object> row = db.sql("""
                        SELECT display_name, status, quota_tokens, rate_limit_capacity,
                               rate_limit_refill, semantic_cache_enabled, similarity_threshold
                          FROM tenants WHERE tenant_id = 'acme'
                        """)
                .fetch().one().block(Duration.ofSeconds(10));

        assertThat(row).isNotNull();
        assertThat(row.get("display_name")).isEqualTo("Acme Corp");
        assertThat(row.get("status")).isEqualTo("ACTIVE");
        assertThat(row.get("quota_tokens")).isEqualTo(2_500_000L);
        assertThat(row.get("rate_limit_capacity")).isEqualTo(200);
        assertThat(row.get("rate_limit_refill")).isEqualTo(50);
        assertThat(row.get("semantic_cache_enabled")).isEqualTo(Boolean.TRUE);
        assertThat((BigDecimal) row.get("similarity_threshold")).isEqualByComparingTo("0.970");

        Map<String, Object> key = db.sql("""
                        SELECT key_hash, fingerprint, label, revoked_at
                          FROM api_keys WHERE tenant_id = 'acme'
                        """)
                .fetch().one().block(Duration.ofSeconds(10));

        assertThat(key).isNotNull();
        // Only the digest is stored, and it is the digest of the key the caller received.
        assertThat(key.get("key_hash")).isEqualTo(ApiKeys.sha256Hex(tenant.apiKey()));
        assertThat(key.get("fingerprint")).isEqualTo(tenant.fingerprint());
        assertThat(key.get("label")).isEqualTo("first key");
        assertThat(key.get("revoked_at")).isNull();
    }

    @Test
    @DisplayName("the outbox row is unpublished, addressed to the tenant topic, "
            + "and holds a readable event")
    void outboxRowIsReadyForTheRelay() throws Exception {
        provisioner.provision(request("acme")).block(Duration.ofSeconds(20));

        Map<String, Object> event = db.sql("""
                        SELECT aggregate_id, event_type, topic, partition_key,
                               payload::text AS payload, published_at, attempts
                          FROM control_outbox
                        """)
                .fetch().one().block(Duration.ofSeconds(10));

        assertThat(event).isNotNull();
        assertThat(event.get("aggregate_id")).isEqualTo("acme");
        assertThat(event.get("event_type")).isEqualTo("TENANT_CREATED");
        assertThat(event.get("topic")).isEqualTo(GatewayEvents.TOPIC_TENANT);
        // The partition key: a tenant's events must stay ordered relative to one another.
        assertThat(event.get("partition_key")).isEqualTo("acme");
        // Unpublished, so the relay will pick it up. published_at is what makes the
        // handoff idempotent-ish rather than a queue that forgets.
        assertThat(event.get("published_at")).isNull();
        assertThat(event.get("attempts")).isEqualTo(0);
        // PARSED, not string-matched. jsonb is not text storage: Postgres parses the
        // value and re-serialises it in its own normal form, which reorders the keys,
        // inserts a space after each colon, and prints 0.970 as 0.97. The first version
        // of this assertion looked for the exact bytes the producer wrote and failed on
        // a payload that was entirely correct.
        //
        // Worth knowing beyond this test: the relay sends payload::text to Kafka, so what
        // consumers receive is Postgres's rendering, not the producer's. Harmless while
        // consumers parse JSON - and fatal the day anything signs the payload, because
        // the signature would be over bytes that no longer exist.
        GatewayEvents.TenantEvent payload = objectMapper.readValue(
                (String) event.get("payload"), GatewayEvents.TenantEvent.class);

        assertThat(payload.schemaVersion()).isEqualTo(GatewayEvents.SCHEMA_VERSION);
        assertThat(payload.tenantId()).isEqualTo("acme");
        assertThat(payload.type()).isEqualTo(GatewayEvents.TenantEvent.Type.TENANT_CREATED);
        assertThat(payload.quotaTokens()).isEqualTo(2_500_000L);
        assertThat(payload.similarityThreshold()).isEqualTo(0.970d);
        // The digest, never the key.
        assertThat(payload.apiKeyHash()).hasSize(64).matches("[0-9a-f]{64}");
    }

    @Test
    @DisplayName("a duplicate tenant id writes NOTHING - no key, and above all no event")
    void duplicateRollsBackEverything() {
        provisioner.provision(request("acme")).block(Duration.ofSeconds(20));
        assertThat(count("SELECT count(*) FROM control_outbox")).isEqualTo(1L);

        StepVerifier.create(provisioner.provision(request("acme")))
                .expectError(DataIntegrityViolationException.class)
                .verify(Duration.ofSeconds(20));

        // This is the assertion the whole pattern exists for. An outbox row surviving a
        // rolled-back tenant would announce a tenant that does not exist, and every
        // consumer would act on it: index a key, create a dashboard, start billing.
        assertThat(count("SELECT count(*) FROM control_outbox")).isEqualTo(1L);
        assertThat(count("SELECT count(*) FROM api_keys")).isEqualTo(1L);
        assertThat(count("SELECT count(*) FROM tenants")).isEqualTo(1L);
    }

    @Test
    @DisplayName("the key digest and the quota land in Redis, where the gateway reads them")
    void cachesAreWarmed() {
        ProvisionedTenant tenant =
                provisioner.provision(request("acme")).block(Duration.ofSeconds(20));

        assertThat(tenant).isNotNull();
        String digest = ApiKeys.sha256Hex(tenant.apiKey());

        // Exactly the key RedisApiKeyRegistry looks up. Without this write, a provisioned
        // tenant could not make a single authenticated request.
        StepVerifier.create(redis.opsForValue().get("apikey:" + digest))
                .expectNext("acme")
                .verifyComplete();

        // And exactly the key the gateway's quota registry reads, hash tag included.
        StepVerifier.create(redis.opsForValue().get("{tenant:acme}:quota"))
                .expectNext("2500000")
                .verifyComplete();
    }

    @Test
    @DisplayName("the reconcile restores a digest Redis has lost, and skips a suspended tenant")
    void reconcileRestoresAndExcludes() {
        ProvisionedTenant acme =
                provisioner.provision(request("acme")).block(Duration.ofSeconds(20));
        ProvisionedTenant globex =
                provisioner.provision(request("globex")).block(Duration.ofSeconds(20));

        assertThat(acme).isNotNull();
        assertThat(globex).isNotNull();
        String acmeDigest = ApiKeys.sha256Hex(acme.apiKey());
        String globexDigest = ApiKeys.sha256Hex(globex.apiKey());

        // Redis here has no persistence and evicts under pressure, so losing an entry is
        // ordinary rather than exceptional.
        redis.delete("apikey:" + acmeDigest, "apikey:" + globexDigest)
                .block(Duration.ofSeconds(10));

        // One tenant suspended: its key row is untouched, and it must still stop working.
        db.sql("UPDATE tenants SET status = 'SUSPENDED' WHERE tenant_id = 'globex'")
                .fetch().rowsUpdated().block(Duration.ofSeconds(10));

        assertThat(keyPublisher.reconcile().block(Duration.ofSeconds(20))).isEqualTo(1L);

        StepVerifier.create(redis.opsForValue().get("apikey:" + acmeDigest))
                .expectNext("acme")
                .verifyComplete();
        StepVerifier.create(redis.opsForValue().get("apikey:" + globexDigest)
                        .switchIfEmpty(Mono.just("<absent>")))
                .expectNext("<absent>")
                .verifyComplete();
    }

    @Test
    @DisplayName("revocation removes the digest from the index")
    void revocationRemovesTheDigest() {
        ProvisionedTenant tenant =
                provisioner.provision(request("acme")).block(Duration.ofSeconds(20));

        assertThat(tenant).isNotNull();
        String digest = ApiKeys.sha256Hex(tenant.apiKey());

        StepVerifier.create(keyPublisher.revoke(digest)).verifyComplete();

        StepVerifier.create(redis.opsForValue().get("apikey:" + digest)
                        .switchIfEmpty(Mono.just("<absent>")))
                .expectNext("<absent>")
                .verifyComplete();
    }
}
