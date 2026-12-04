package io.vasanth.gateway.common.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Issuing and digesting API keys.
 *
 * <h2>Why this is in {@code common}</h2>
 *
 * <p>The control plane issues a key and stores its digest; the gateway digests a presented
 * key and looks the digest up. Those are two deployables that must agree on the digest
 * byte for byte, and they previously agreed only by each having written the same six lines.
 * A difference in encoding, case or algorithm would not fail a build or raise an error - it
 * would reject every key, and look exactly like a configuration problem.
 *
 * <h2>Why a plain digest rather than bcrypt or Argon2</h2>
 *
 * <p>Password hashing is deliberately slow to make guessing expensive. That reasoning does
 * not transfer here: a key from {@link #newSecret()} is 256 bits of {@link SecureRandom}
 * output, so there is no dictionary to attack and no human-chosen pattern to exploit.
 * Guessing one is infeasible regardless of hash speed, and a slow KDF would add
 * milliseconds to a 2 ms authentication budget on every request for no security gain.
 *
 * <h2>What a leaked digest gives an attacker</h2>
 *
 * <p>Nothing usable. Authentication digests the <em>presented</em> key and compares
 * digests, so possession of a digest does not let anyone authenticate - they would need a
 * preimage. That is what makes it safe to store digests in Postgres, index them in Redis
 * and carry them in a Kafka event, while the key itself exists exactly once: in the
 * response to the call that created it.
 */
public final class ApiKeys {

    /** Marks a string as one of our keys in logs and support tickets. */
    public static final String PREFIX = "sk-";

    /** Characters of the hex digest kept as a human-readable identifier. */
    public static final int FINGERPRINT_LENGTH = 16;

    /** 256 bits. Enough that brute force is not a consideration at any scale. */
    private static final int SECRET_BYTES = 32;

    private static final String ALGORITHM = "SHA-256";

    private static final HexFormat HEX = HexFormat.of();

    /**
     * One shared instance, seeded by the OS.
     *
     * <p>{@link SecureRandom} is thread-safe, and reseeding per call would be slower
     * without being stronger. {@link java.util.Random} here would be a real vulnerability:
     * its state is recoverable from a couple of outputs, so one leaked key would predict
     * every key issued afterwards.
     */
    private static final SecureRandom RANDOM = new SecureRandom();

    private ApiKeys() {
        // utility holder
    }

    /**
     * A new key, to be shown to the caller once and never stored.
     *
     * <p>Base64url rather than hex: the same 256 bits in 43 characters instead of 64, and
     * no characters that need escaping in a header, a URL or a shell command.
     */
    public static String newSecret() {
        byte[] raw = new byte[SECRET_BYTES];
        RANDOM.nextBytes(raw);
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    /** Lowercase hex SHA-256 of {@code value}. The only form ever written down. */
    public static String sha256Hex(String value) {
        Objects.requireNonNull(value, "value must not be null");
        try {
            MessageDigest digest = MessageDigest.getInstance(ALGORITHM);
            return HEX.formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandatory in every conforming JRE. If it is genuinely missing
            // there is no safe way to store a credential, so failing loudly is correct.
            throw new IllegalStateException("SHA-256 is unavailable in this JRE", e);
        }
    }

    /**
     * The leading {@value #FINGERPRINT_LENGTH} characters of a digest.
     *
     * <p>Lets a human identify which key was used - in a key list, an audit export, a
     * support conversation - without any part of the system displaying something that
     * could authenticate. 64 bits of a digest is far too little to invert and far more
     * than enough to tell two of a tenant's keys apart.
     */
    public static String fingerprint(String digestHex) {
        Objects.requireNonNull(digestHex, "digestHex must not be null");
        if (digestHex.length() < FINGERPRINT_LENGTH) {
            throw new IllegalArgumentException(
                    "expected at least " + FINGERPRINT_LENGTH + " hex characters, got "
                            + digestHex.length());
        }
        return digestHex.substring(0, FINGERPRINT_LENGTH);
    }
}
