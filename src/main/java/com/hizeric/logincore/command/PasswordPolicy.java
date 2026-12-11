package com.hizeric.logincore.command;

import java.nio.charset.StandardCharsets;

// BCrypt truncates at 72 UTF-8 bytes; legacy hashes from longer passwords still verify truncated.
public final class PasswordPolicy {

    private static final int MIN_BYTES = 6;
    private static final int MAX_BYTES = 72;

    private PasswordPolicy() {
    }

    public static boolean valid(String password) {
        if (password == null || password.isBlank()) {
            return false;
        }
        int length = password.getBytes(StandardCharsets.UTF_8).length;
        return length >= MIN_BYTES && length <= MAX_BYTES;
    }
}
