package io.vasanth.gateway.control.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;

/**
 * The request body: its defaults, and the constraints that keep bad input out of SQL.
 *
 * <p>Both halves matter for a different reason. The defaults must equal the column
 * defaults, or the API and the database disagree about what a tenant was created with.
 * The constraints must reject what the CHECK constraints would reject, so the caller gets
 * a 400 explaining the problem instead of a 500 from a constraint violation.
 */
class ProvisionTenantRequestTest {

    private static ValidatorFactory factory;
    private static Validator validator;

    @BeforeAll
    static void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void tearDown() {
        factory.close();
    }

    private static ProvisionTenantRequest minimal() {
        return new ProvisionTenantRequest(
                "acme", "Acme Corp", null, null, null, null, null, null);
    }

    @Test
    @DisplayName("omitted limits take the same defaults the tenants table declares")
    void defaultsMatchTheDdl() {
        ProvisionTenantRequest request = minimal();

        assertThat(request.quotaTokens()).isEqualTo(1_000_000L);
        assertThat(request.rateLimitCapacity()).isEqualTo(100);
        assertThat(request.rateLimitRefill()).isEqualTo(20);
        assertThat(request.similarityThreshold()).isEqualByComparingTo("0.950");
        assertThat(request.keyLabel()).isEmpty();
    }

    @Test
    @DisplayName("Tier 2 defaults to OFF")
    void semanticCacheDefaultsOff() {
        // Measured, not cautious: for prompts built from a template with an identifier
        // substituted in, the false matches score higher (0.9987) than the genuine
        // paraphrases (0.51-0.91), so no threshold separates them.
        assertThat(minimal().semanticCacheEnabled()).isFalse();

        assertThat(new ProvisionTenantRequest(
                "acme", "Acme", null, null, null, true, null, null)
                .semanticCacheEnabled()).isTrue();
    }

    @Test
    @DisplayName("an explicit value is never overwritten by a default")
    void explicitValuesSurvive() {
        ProvisionTenantRequest request = new ProvisionTenantRequest(
                "acme", "Acme", 0L, 1, 1, true, new BigDecimal("1.000"), "ci");

        // Zero is the interesting one: a primitive long with a zero default could not
        // tell "no quota" from "not specified".
        assertThat(request.quotaTokens()).isZero();
        assertThat(request.rateLimitCapacity()).isEqualTo(1);
        assertThat(request.keyLabel()).isEqualTo("ci");
    }

    @Test
    @DisplayName("a valid request has no violations")
    void validRequestPasses() {
        assertThat(validator.validate(minimal())).isEmpty();
    }

    @Test
    @DisplayName("a tenant id outside the allowed character set is rejected")
    void rejectsBadTenantId() {
        // Upper case, dots and spaces all break something downstream: the id is a Redis
        // cluster hash tag, a Kafka partition key and a shard-ring input.
        for (String bad : new String[] {"Acme", "ac", "acme.corp", "acme corp", "_acme", ""}) {
            Set<ConstraintViolation<ProvisionTenantRequest>> violations = validator.validate(
                    new ProvisionTenantRequest(bad, "Acme", null, null, null, null, null, null));

            assertThat(violations)
                    .as("tenant id %s must be rejected", bad)
                    .isNotEmpty();
        }
    }

    @Test
    @DisplayName("a similarity threshold below the database floor is rejected here first")
    void rejectsThresholdBelowFloor() {
        Set<ConstraintViolation<ProvisionTenantRequest>> violations = validator.validate(
                new ProvisionTenantRequest(
                        "acme", "Acme", null, null, null, true, new BigDecimal("0.800"), null));

        // The CHECK constraint would also refuse this. Catching it here is what turns a
        // 500 into a 400 that names the field.
        assertThat(violations).singleElement()
                .satisfies(violation -> assertThat(violation.getPropertyPath())
                        .hasToString("similarityThreshold"));
    }

    @Test
    @DisplayName("a negative quota or a zero rate limit is rejected")
    void rejectsImpossibleLimits() {
        assertThat(validator.validate(new ProvisionTenantRequest(
                "acme", "Acme", -1L, null, null, null, null, null))).isNotEmpty();
        assertThat(validator.validate(new ProvisionTenantRequest(
                "acme", "Acme", null, 0, null, null, null, null))).isNotEmpty();
        assertThat(validator.validate(new ProvisionTenantRequest(
                "acme", "Acme", null, null, 0, null, null, null))).isNotEmpty();
    }

    @Test
    @DisplayName("a blank display name is rejected")
    void rejectsBlankDisplayName() {
        assertThat(validator.validate(new ProvisionTenantRequest(
                "acme", "   ", null, null, null, null, null, null))).isNotEmpty();
    }
}
