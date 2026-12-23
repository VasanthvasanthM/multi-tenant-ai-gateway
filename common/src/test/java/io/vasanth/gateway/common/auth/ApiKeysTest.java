package io.vasanth.gateway.common.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Key issuance and digesting.
 *
 * <p>The digest is a contract between two deployables - the control plane writes the index
 * and the gateway reads it - so a known-answer test is the point of this class, not a
 * formality. A change to encoding, case or algorithm would reject every key in production
 * and look exactly like a misconfigured Redis.
 */
class ApiKeysTest {

    @Test
    @DisplayName("the digest matches the published SHA-256 of a known input")
    void knownAnswer() {
        // The standard test vector. If this line ever has to change, every key in every
        // environment has just been invalidated, and the test says so before the deploy.
        assertThat(ApiKeys.sha256Hex("abc")).isEqualTo(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    @Test
    @DisplayName("the digest is lowercase hex of exactly 64 characters")
    void digestShape() {
        String digest = ApiKeys.sha256Hex(ApiKeys.newSecret());

        // 256 bits at 4 bits a character. Fixed for any input length, which is what lets
        // the Redis key length be predicted at all.
        assertThat(digest).hasSize(64).matches("[0-9a-f]{64}");
    }

    @Test
    @DisplayName("a key is prefixed, 256 bits, and URL-safe")
    void secretShape() {
        String secret = ApiKeys.newSecret();

        assertThat(secret).startsWith(ApiKeys.PREFIX);
        // 32 bytes as unpadded base64url is 43 characters.
        assertThat(secret.substring(ApiKeys.PREFIX.length()))
                .hasSize(43)
                .matches("[A-Za-z0-9_-]{43}");
    }

    @Test
    @DisplayName("keys do not repeat")
    void secretsAreUnique() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 1_000; i++) {
            seen.add(ApiKeys.newSecret());
        }
        // A collision here would mean the generator is not random, which is the one
        // failure mode of a credential generator that cannot be noticed in production.
        assertThat(seen).hasSize(1_000);
    }

    @Test
    @DisplayName("the fingerprint is the first 16 characters and nothing more")
    void fingerprint() {
        String digest = ApiKeys.sha256Hex("abc");

        assertThat(ApiKeys.fingerprint(digest)).isEqualTo("ba7816bf8f01cfea");
        assertThat(ApiKeys.fingerprint(digest)).hasSize(ApiKeys.FINGERPRINT_LENGTH);
        // 64 bits: far too little to invert, far more than enough to tell two keys apart.
        assertThat(digest).startsWith(ApiKeys.fingerprint(digest));
    }

    @Test
    @DisplayName("a fingerprint of something that is not a digest is refused")
    void fingerprintRejectsShortInput() {
        // Better to fail at the call site than to return a 4-character "fingerprint" that
        // looks usable and collides with every other short one.
        assertThatThrownBy(() -> ApiKeys.fingerprint("abcd"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("16");
    }

    @Test
    @DisplayName("the same key always digests identically")
    void deterministic() {
        String secret = ApiKeys.newSecret();

        assertThat(ApiKeys.sha256Hex(secret)).isEqualTo(ApiKeys.sha256Hex(secret));
    }
}
