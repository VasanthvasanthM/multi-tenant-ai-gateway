package io.vasanth.gateway.control.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.vasanth.gateway.common.auth.ApiKeys;
import io.vasanth.gateway.common.event.GatewayEvents;
import io.vasanth.gateway.control.quota.TenantQuotaPublisher;
import reactor.core.publisher.Mono;

/**
 * Provisioning, with the database and both caches stubbed.
 *
 * <p>Three properties are worth a unit test rather than an integration test, because they
 * are about ordering and about what is written where - not about SQL:
 *
 * <ol>
 *   <li>the key is returned in plaintext exactly once, and only its digest is persisted;
 *   <li>the caches are warmed <b>after</b> the transaction, never before;
 *   <li>the outbox payload is the shape a consumer will actually receive.
 * </ol>
 */
class TenantProvisionerTest {

    private static final Instant FIXED = Instant.parse("2026-12-02T10:15:30Z");

    private TenantProvisioner provisioner;
    private TenantProvisioningRepository repository;
    private List<String> order;
    private List<TenantProvisioningRepository.NewTenant> inserted;
    private ObjectMapper objectMapper;
    private boolean insertFails;

    @BeforeEach
    void setUp() {
        order = new ArrayList<>();
        inserted = new ArrayList<>();
        insertFails = false;
        objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

        repository = mock(TenantProvisioningRepository.class);
        when(repository.insert(any())).thenAnswer(invocation -> {
            if (insertFails) {
                return Mono.error(new IllegalStateException("duplicate"));
            }
            order.add("insert");
            inserted.add(invocation.getArgument(0));
            return Mono.empty();
        });

        TenantQuotaPublisher quota = mock(TenantQuotaPublisher.class);
        when(quota.publish(anyString(), anyLong())).thenAnswer(invocation -> {
            order.add("quota");
            return Mono.empty();
        });

        ApiKeyIndexPublisher keys = mock(ApiKeyIndexPublisher.class);
        when(keys.publish(anyString(), anyString())).thenAnswer(invocation -> {
            order.add("key:" + invocation.getArgument(0));
            return Mono.empty();
        });

        provisioner = new TenantProvisioner(
                repository, quota, keys, objectMapper,
                Clock.fixed(FIXED, ZoneOffset.UTC), new SimpleMeterRegistry());
    }

    private static ProvisionTenantRequest request() {
        return new ProvisionTenantRequest(
                "acme", "Acme Corp", 2_500_000L, 200, 50, true,
                new BigDecimal("0.970"), "ci");
    }

    private ProvisionedTenant provision() {
        ProvisionedTenant tenant = provisioner.provision(request()).block(Duration.ofSeconds(5));
        assertThat(tenant).isNotNull();
        return tenant;
    }

    @Test
    @DisplayName("the key is returned in plaintext and only its digest is persisted")
    void keyIsReturnedOnceAndStoredAsADigest() {
        ProvisionedTenant tenant = provision();

        assertThat(tenant.apiKey()).startsWith(ApiKeys.PREFIX);

        TenantProvisioningRepository.NewTenant row = inserted.get(0);
        assertThat(row.keyHash()).isEqualTo(ApiKeys.sha256Hex(tenant.apiKey()));
        // The thing that must never happen: the key itself reaching a column, a log or
        // an event. There is no second chance to show it, and no need for one.
        assertThat(row.keyHash()).isNotEqualTo(tenant.apiKey());
        assertThat(row.fingerprint()).isEqualTo(tenant.fingerprint()).hasSize(16);
        assertThat(row.eventPayload()).doesNotContain(tenant.apiKey());
    }

    @Test
    @DisplayName("the caches are warmed only after the transaction commits")
    void cachesAreWarmedAfterTheInsert() {
        provision();

        // Warming first would, on a rolled-back transaction, leave a key digest in Redis
        // that authenticates a tenant which does not exist: a credential for nothing,
        // created by a failure.
        assertThat(order).hasSize(3);
        assertThat(order.get(0)).isEqualTo("insert");
        assertThat(order.get(1)).isEqualTo("quota");
        assertThat(order.get(2)).startsWith("key:");
    }

    @Test
    @DisplayName("a failed insert warms nothing")
    void failedInsertWarmsNothing() {
        insertFails = true;

        assertThat(provisioner.provision(request())
                .onErrorReturn(new ProvisionedTenant("x", "x", "x", 0L, "FAILED"))
                .block(Duration.ofSeconds(5)))
                .extracting(ProvisionedTenant::status).isEqualTo("FAILED");

        assertThat(order).isEmpty();
    }

    @Test
    @DisplayName("the outbox row carries the tenant topic, the tenant as partition key, "
            + "and a readable event")
    void outboxRowIsAddressedCorrectly() throws Exception {
        provision();

        TenantProvisioningRepository.NewTenant row = inserted.get(0);
        assertThat(row.topic()).isEqualTo(GatewayEvents.TOPIC_TENANT);
        assertThat(row.eventType())
                .isEqualTo(GatewayEvents.TenantEvent.Type.TENANT_CREATED.name());
        // The repository binds tenantId to both aggregate_id and partition_key, so a
        // tenant's events stay ordered relative to one another.
        assertThat(row.tenantId()).isEqualTo("acme");

        JsonNode payload = objectMapper.readTree(row.eventPayload());
        assertThat(payload.get("v").asInt()).isEqualTo(GatewayEvents.SCHEMA_VERSION);
        assertThat(payload.get("tid").asText()).isEqualTo("acme");
        assertThat(payload.get("type").asText()).isEqualTo("TENANT_CREATED");
        assertThat(payload.get("key").asText()).isEqualTo(row.keyHash());
        assertThat(payload.get("quota").asLong()).isEqualTo(2_500_000L);
        assertThat(payload.get("thr").asDouble()).isEqualTo(0.970d);
    }

    @Test
    @DisplayName("the event timestamp comes from the injected clock, not the wall clock")
    void eventUsesTheInjectedClock() throws Exception {
        provision();

        // A test that cannot pin time cannot assert on an event's contents, which is the
        // reason the Clock is a bean in the first place.
        GatewayEvents.TenantEvent event = objectMapper.readValue(
                inserted.get(0).eventPayload(), GatewayEvents.TenantEvent.class);
        assertThat(event.occurredAt()).isEqualTo(FIXED);
    }

    @Test
    @DisplayName("the limits reach the repository unchanged")
    void limitsArePassedThrough() {
        provision();

        TenantProvisioningRepository.NewTenant row = inserted.get(0);
        assertThat(row.displayName()).isEqualTo("Acme Corp");
        assertThat(row.quotaTokens()).isEqualTo(2_500_000L);
        assertThat(row.rateLimitCapacity()).isEqualTo(200);
        assertThat(row.rateLimitRefill()).isEqualTo(50);
        assertThat(row.semanticCacheEnabled()).isTrue();
        assertThat(row.similarityThreshold()).isEqualByComparingTo("0.970");
        assertThat(row.keyLabel()).isEqualTo("ci");
    }
}
