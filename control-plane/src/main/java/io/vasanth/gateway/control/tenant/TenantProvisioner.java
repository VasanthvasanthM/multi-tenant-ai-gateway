package io.vasanth.gateway.control.tenant;

import java.time.Clock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.vasanth.gateway.common.auth.ApiKeys;
import io.vasanth.gateway.common.event.GatewayEvents;
import io.vasanth.gateway.control.quota.TenantQuotaPublisher;
import reactor.core.publisher.Mono;

/**
 * Creates a tenant: one transaction, then two cache warms that cannot fail it.
 *
 * <h2>Order matters, and this is the order</h2>
 *
 * <pre>
 *   1. generate a key, keep only its digest
 *   2. ONE transaction: tenants + api_keys + control_outbox
 *   3. warm Redis: the quota value and the key digest
 *   4. return the key, once
 * </pre>
 *
 * <p>Step 3 is deliberately <b>after</b> the commit. Warming first would, on a rolled-back
 * transaction, leave a key digest in Redis that authenticates a tenant which does not
 * exist - a credential for nothing, created by a failure. Warming afterwards can only
 * leave the reverse: a committed tenant whose cache entries are late, which the reconcile
 * in {@link ApiKeyIndexPublisher} resolves within the minute.
 *
 * <h2>Why this is not a saga</h2>
 *
 * <p>The project has an orchestrator, and using it here would be wrong. A saga exists to
 * compensate steps that have already succeeded when a later one fails - and neither warm
 * can fail: both resolve their own errors and the database remains correct either way.
 * There is nothing to compensate, so a saga would add persisted state, a compensation path
 * that can never run, and the suggestion that this flow is riskier than it is.
 *
 * <p>Provisioning becomes a saga the moment a step is added that cannot be undone by the
 * transaction - creating a cloud resource, charging a card, calling a vendor.
 */
@Service
public class TenantProvisioner {

    private static final Logger log = LoggerFactory.getLogger(TenantProvisioner.class);

    private final TenantProvisioningRepository repository;
    private final TenantQuotaPublisher quotaPublisher;
    private final ApiKeyIndexPublisher keyPublisher;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final Counter provisioned;

    public TenantProvisioner(
            TenantProvisioningRepository repository,
            TenantQuotaPublisher quotaPublisher,
            ApiKeyIndexPublisher keyPublisher,
            ObjectMapper objectMapper,
            Clock clock,
            MeterRegistry meterRegistry) {
        this.repository = repository;
        this.quotaPublisher = quotaPublisher;
        this.keyPublisher = keyPublisher;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.provisioned = Counter.builder("control_plane.tenants.provisioned")
                .register(meterRegistry);
    }

    /**
     * Provisions one tenant.
     *
     * @return the tenant, carrying the only copy of its API key
     */
    public Mono<ProvisionedTenant> provision(ProvisionTenantRequest request) {
        String secret = ApiKeys.newSecret();
        String keyHash = ApiKeys.sha256Hex(secret);
        String fingerprint = ApiKeys.fingerprint(keyHash);

        // fromCallable, so a serialisation failure becomes an error signal on this Mono
        // rather than an exception thrown during assembly.
        return Mono.fromCallable(() -> newTenant(request, keyHash, fingerprint))
                .flatMap(repository::insert)
                .then(Mono.defer(() -> warmCaches(request, keyHash)))
                .then(Mono.fromCallable(() -> {
                    provisioned.increment();
                    log.info("provisioned tenant {} with key {} (quota {} tokens)",
                            request.tenantId(), fingerprint, request.quotaTokens());
                    return new ProvisionedTenant(
                            request.tenantId(), secret, fingerprint,
                            request.quotaTokens(), "ACTIVE");
                }));
    }

    private TenantProvisioningRepository.NewTenant newTenant(
            ProvisionTenantRequest request, String keyHash, String fingerprint) {

        GatewayEvents.TenantEvent event = new GatewayEvents.TenantEvent(
                GatewayEvents.SCHEMA_VERSION,
                request.tenantId(),
                GatewayEvents.TenantEvent.Type.TENANT_CREATED,
                // The DIGEST, never the key. A consumer indexes this value; possession of
                // it does not authenticate, because authentication digests what was
                // presented and compares digests.
                keyHash,
                request.quotaTokens(),
                request.similarityThreshold().doubleValue(),
                clock.instant());

        return new TenantProvisioningRepository.NewTenant(
                request.tenantId(),
                request.displayName(),
                request.quotaTokens(),
                request.rateLimitCapacity(),
                request.rateLimitRefill(),
                request.semanticCacheEnabled(),
                request.similarityThreshold(),
                keyHash,
                fingerprint,
                request.keyLabel(),
                event.type().name(),
                GatewayEvents.TOPIC_TENANT,
                serialise(event));
    }

    private String serialise(GatewayEvents.TenantEvent event) {
        try {
            return objectMapper.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            // Unreachable for a record of primitives and an Instant, and if it ever
            // happens the correct outcome is no tenant rather than a tenant nobody can
            // be told about.
            throw new IllegalStateException("could not serialise the tenant event", e);
        }
    }

    /**
     * Both warms, neither of which can fail the call.
     *
     * <p>Sequential rather than parallel on purpose: the quota value is useless without a
     * key to authenticate with, so if only one of the two lands it should be the quota -
     * and the key, published second, is the one whose absence is visible immediately and
     * therefore the one worth retrying soonest.
     */
    private Mono<Void> warmCaches(ProvisionTenantRequest request, String keyHash) {
        return quotaPublisher.publish(request.tenantId(), request.quotaTokens())
                .then(keyPublisher.publish(keyHash, request.tenantId()));
    }
}
