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

    /** Parsed log2 rounds from a BCrypt hash, or -1 if they cannot be parsed. */
    static int roundsOf(String hash) {
        try {
            return Integer.parseInt(hash.substring(4, 6));
        } catch (RuntimeException ex) {
            return -1;
        }
    }
}
