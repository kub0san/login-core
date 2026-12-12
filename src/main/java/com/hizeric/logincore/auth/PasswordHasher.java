package com.hizeric.logincore.auth;

/**
 * Legacy AuthMe password-hash compatibility for login-core.
 *
 * <p>Only BCrypt ({@code $2a$}, {@code $2b$}, {@code $2y$}) is verified. Argon2
 * and every other hash format are deliberately unsupported: they fail closed so
 * an unknown hash is never mistaken for "no password". The vendored algorithm
 * and its provenance are in {@link BCrypt}.
 */
public final class PasswordHasher {

    private static final int MAX_ACCEPTED_ROUNDS = 15;

    /** Cost applied to every newly written password hash (#32 rehash-on-login target). */
    public static final int CURRENT_ROUNDS = 12;

    /** Fixed cost-12 hash verified (and discarded) on missing/unsupported paths, so those
     *  paths pay the same BCrypt cost as a real verify (#32 timing oracle). The plaintext
     *  behind it is irrelevant: {@link #dummyVerify} never trusts the outcome. */
    private static final String DUMMY_HASH =
        "$2a$12$KRxoeT1oe.GFtPmhp2Tw2.syxKbPt8siFNdCKy2o.Mo5VLP463MEm";

    private PasswordHasher() {
    }

    /** True only for a well-formed BCrypt hash with rounds in [4, 15]. */
    public static boolean isSupported(String hash) {
        if (hash == null || hash.length() != 60) {
            return false;
        }
        if (!hash.startsWith("$2a$") && !hash.startsWith("$2b$") && !hash.startsWith("$2y$")) {
            return false;
        }
        if (!Character.isDigit(hash.charAt(4)) || !Character.isDigit(hash.charAt(5))) {
            return false;
        }
        int rounds = roundsOf(hash);
        if (rounds < 4 || rounds > MAX_ACCEPTED_ROUNDS) {
            return false;
        }
        if (hash.charAt(6) != '$') {
            return false;
        }
        for (int i = 7; i < hash.length(); i++) {
            if (BCrypt.char64(hash.charAt(i)) < 0) {
                return false;
            }
        }
        return true;
    }

    /** True only when {@code plain} matches a supported BCrypt hash. */
    public static boolean verify(String plain, String hash) {
        if (plain == null || !isSupported(hash)) {
            return false;
        }
        // Defense in depth: an over-limit hash must never reach BCrypt.checkpw,
        // which would otherwise run 2^rounds iterations.
        if (roundsOf(hash) > MAX_ACCEPTED_ROUNDS) {
            return false;
        }
        try {
            return BCrypt.checkpw(plain, hash);
        } catch (RuntimeException ex) {
            // A truncated or malformed hash must fail closed, not throw into the login flow.
            return false;
        }
    }

    /**
     * Runs a real BCrypt verification against {@link #DUMMY_HASH} and discards the result.
     * Used where no usable stored hash exists, so the attempt costs the same as a real
     * verify. Always returns false.
     */
    public static boolean dummyVerify(String plain) {
        verify(plain == null ? "" : plain, DUMMY_HASH);
        return false;
    }

    /** Parsed log2 rounds from a BCrypt hash, or -1 if they cannot be parsed. */
    public static int roundsOf(String hash) {
        try {
            return Integer.parseInt(hash.substring(4, 6));
        } catch (RuntimeException ex) {
            return -1;
        }
    }
}
