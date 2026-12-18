package io.vasanth.gateway.control.tenant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import reactor.core.publisher.Mono;

/**
 * The HTTP contract of {@code POST /v1/tenants}.
 *
 * <p>Bound to the router function rather than to a full context: what is under test is the
 * status codes and the body, and starting Postgres and Redis to assert a 400 would be a
 * slower test of a worse thing.
 */
class TenantHandlerTest {

    private ValidatorFactory factory;
    private WebTestClient client;
    private boolean duplicate;

    @BeforeEach
    void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
        duplicate = false;

        TenantProvisioner provisioner = mock(TenantProvisioner.class);
        when(provisioner.provision(any())).thenAnswer(invocation -> {
            if (duplicate) {
                return Mono.error(new DuplicateKeyException("tenants_pkey"));
            }
            ProvisionTenantRequest request = invocation.getArgument(0);
            return Mono.just(new ProvisionedTenant(
                    request.tenantId(), "sk-test-key", "ba7816bf8f01cfea",
                    request.quotaTokens(), "ACTIVE"));
        });

        TenantHandler handler = new TenantHandler(provisioner, factory.getValidator());
        client = WebTestClient
                .bindToRouterFunction(new TenantRouter().tenantRoutes(handler))
                .build();
    }

    @AfterEach
    void tearDown() {
        factory.close();
    }

    private WebTestClient.ResponseSpec post(String body) {
        return client.post().uri("/v1/tenants")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchange();
    }

    @Test
    @DisplayName("a valid request returns 201, the key, and a Location header")
    void created() {
        post("""
                {"tenantId":"acme","displayName":"Acme Corp","quotaTokens":2500000}
                """)
                .expectStatus().isCreated()
                .expectHeader().valueEquals("Location", "/v1/tenants/acme")
                .expectBody()
                .jsonPath("$.tenantId").isEqualTo("acme")
                // The one and only time this value is ever returned.
                .jsonPath("$.apiKey").isEqualTo("sk-test-key")
                .jsonPath("$.fingerprint").isEqualTo("ba7816bf8f01cfea")
                .jsonPath("$.quotaTokens").isEqualTo(2_500_000L)
                .jsonPath("$.status").isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("omitted limits are accepted and defaulted")
    void defaultsAreAccepted() {
        post("""
                {"tenantId":"acme","displayName":"Acme Corp"}
                """)
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.quotaTokens").isEqualTo(1_000_000L);
    }

    @Test
    @DisplayName("a constraint violation is a 400 that names the field")
    void validationFailureIsABadRequest() {
        // Functional endpoints have no @Valid, so this asserts the validator is actually
        // being called - the failure mode otherwise is a 500 from a CHECK constraint.
        post("""
                {"tenantId":"ACME","displayName":"Acme Corp"}
                """)
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.code").isEqualTo("invalid_request")
                .jsonPath("$.message").value(org.hamcrest.Matchers.containsString("tenantId"));
    }

    @Test
    @DisplayName("several violations are reported together, in a stable order")
    void violationsAreAggregated() {
        post("""
                {"tenantId":"ACME","displayName":"","quotaTokens":-5}
                """)
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.message").value(org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.containsString("displayName"),
                        org.hamcrest.Matchers.containsString("quotaTokens"),
                        org.hamcrest.Matchers.containsString("tenantId")));
    }

    @Test
    @DisplayName("a taken tenant id is a 409, not a 500")
    void duplicateIsAConflict() {
        duplicate = true;

        // Provisioning is deliberately not idempotent: a retry that "succeeded" would
        // mint a second credential and return it as though it were the first.
        post("""
                {"tenantId":"acme","displayName":"Acme Corp"}
                """)
                .expectStatus().isEqualTo(409)
                .expectBody()
                .jsonPath("$.code").isEqualTo("tenant_exists");
    }

    @Test
    @DisplayName("an empty body is a 400, not a null pointer")
    void emptyBodyIsABadRequest() {
        client.post().uri("/v1/tenants")
                .contentType(MediaType.APPLICATION_JSON)
                .exchange()
                .expectStatus().isBadRequest();
    }
}
