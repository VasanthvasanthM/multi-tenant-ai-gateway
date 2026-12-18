package io.vasanth.gateway.control.tenant;

/**
 * The response to a successful provisioning call.
 *
 * <h2>{@code apiKey} is returned exactly once in the lifetime of the tenant</h2>
 *
 * <p>Only its SHA-256 is stored - in {@code api_keys}, in the Redis index and in the
 * tenant event - so there is no second opportunity to display it and no endpoint that
 * could. A caller who loses it must have a new key issued, which is the behaviour every
 * credential-issuing API should have and most retrofit painfully later.
 *
 * <p>The consequence for operators: this response body is a credential. It must not be
 * logged, and the field is deliberately absent from every other representation of a tenant.
 *
 * @param tenantId the identifier the caller asked for
 * @param apiKey the key itself, shown here and nowhere else, ever
 * @param fingerprint first 16 hex characters of the key's digest, safe to display and log
 * @param quotaTokens the budget the tenant was created with
 * @param status lifecycle state; {@code ACTIVE} immediately, because the tenant row and
 *     its announcement commit in one transaction and there is no half-provisioned state
 *     to represent
 */
public record ProvisionedTenant(
        String tenantId,
        String apiKey,
        String fingerprint,
        long quotaTokens,
        String status) {
}
