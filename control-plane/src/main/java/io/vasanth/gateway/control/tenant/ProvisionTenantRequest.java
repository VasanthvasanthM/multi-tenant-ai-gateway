package io.vasanth.gateway.control.tenant;

import java.math.BigDecimal;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * The body of {@code POST /v1/tenants}.
 *
 * <h2>Every limit is optional, and every default matches the DDL</h2>
 *
 * <p>Boxed types, so an omitted field is distinguishable from a zero one, and the canonical
 * constructor substitutes the same defaults the {@code tenants} table declares. Two sets of
 * defaults that can drift is a bug that surfaces as "the API says 100 and the database says
 * something else", so the numbers below are duplicated deliberately and the constants carry
 * the reason.
 *
 * <h2>The tenant id pattern is not cosmetic</h2>
 *
 * <p>It is the Redis cluster hash tag, the Kafka partition key and the shard-ring input, and
 * it appears inside composite keys. Restricting it to {@code [a-z0-9_-]} is what makes key
 * lengths predictable and keeps byte count equal to character count - the same assumption
 * that broke Tier 2 when it counted UTF-16 units instead of code points.
 *
 * @param tenantId stable identifier, used as a partition key and in Redis keys
 * @param displayName human label, shown in the console and in support tooling
 * @param quotaTokens monthly token budget
 * @param rateLimitCapacity token-bucket capacity, i.e. the largest burst allowed
 * @param rateLimitRefill token-bucket refill per second, i.e. the sustained rate
 * @param semanticCacheEnabled whether Tier 2 may answer this tenant's requests
 * @param similarityThreshold Tier-2 floor; the database refuses anything below 0.900
 * @param keyLabel optional label for the key issued with the tenant
 */
public record ProvisionTenantRequest(

        @NotBlank
        @Pattern(regexp = "^[a-z0-9][a-z0-9_-]{2,63}$",
                message = "must be 3-64 characters of a-z, 0-9, underscore or hyphen, "
                        + "starting with a letter or digit")
        String tenantId,

        @NotBlank @Size(max = 200) String displayName,

        @PositiveOrZero Long quotaTokens,

        @Positive Integer rateLimitCapacity,

        @Positive Integer rateLimitRefill,

        Boolean semanticCacheEnabled,

        @DecimalMin("0.900") @DecimalMax("1.000") BigDecimal similarityThreshold,

        @Size(max = 100) String keyLabel) {

    /** Matches {@code tenants.quota_tokens DEFAULT 1000000}. */
    public static final long DEFAULT_QUOTA_TOKENS = 1_000_000L;

    /** Matches {@code tenants.rate_limit_capacity DEFAULT 100}. */
    public static final int DEFAULT_RATE_LIMIT_CAPACITY = 100;

    /** Matches {@code tenants.rate_limit_refill DEFAULT 20}. */
    public static final int DEFAULT_RATE_LIMIT_REFILL = 20;

    /** Matches {@code tenants.similarity_threshold DEFAULT 0.950}. */
    public static final BigDecimal DEFAULT_SIMILARITY_THRESHOLD = new BigDecimal("0.950");

    public ProvisionTenantRequest {
        quotaTokens = quotaTokens == null ? DEFAULT_QUOTA_TOKENS : quotaTokens;
        rateLimitCapacity = rateLimitCapacity == null
                ? DEFAULT_RATE_LIMIT_CAPACITY : rateLimitCapacity;
        rateLimitRefill = rateLimitRefill == null
                ? DEFAULT_RATE_LIMIT_REFILL : rateLimitRefill;

        // Tier 2 defaults OFF, and that is a measured decision rather than caution: for
        // prompts built from a template with an identifier substituted in, the false
        // matches score higher than the genuine paraphrases, so no threshold separates
        // them. See docs/architecture/tier2-measured.md.
        semanticCacheEnabled = semanticCacheEnabled != null && semanticCacheEnabled;

        similarityThreshold = similarityThreshold == null
                ? DEFAULT_SIMILARITY_THRESHOLD : similarityThreshold;
        keyLabel = keyLabel == null ? "" : keyLabel;
    }
}
