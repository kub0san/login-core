package com.hizeric.logincore.command;

import com.hizeric.logincore.config.Settings;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

// BCrypt truncates at 72 UTF-8 bytes; legacy hashes from longer passwords still verify truncated.
// Length bounds are UTF-8 BYTE counts, exactly as historically enforced (6..72).
public final class PasswordPolicy {

    private static final int MIN_BYTES = 6;
    private static final int MAX_BYTES = 72;

    private PasswordPolicy() {
    }

    public static boolean valid(String password) {
        return valid(password, Settings.defaults().passwords());
    }

    /** Settings-driven policy: byte-length bounds, forbidden exact match, optional full-match regex. */
    public static boolean valid(String password, Settings.PasswordSettings policy) {
        if (password == null || password.isBlank() || policy == null) {
            return false;
        }
        int length = password.getBytes(StandardCharsets.UTF_8).length;
        if (length < policy.minLength() || length > policy.maxLength()) {
            return false;
        }
        String lowered = password.toLowerCase(Locale.ROOT);
        for (String forbidden : policy.forbidden()) {
            if (lowered.equals(forbidden)) {
                return false;
            }
        }
        String regex = policy.regex();
        if (regex != null && !regex.isEmpty()) {
            try {
                if (!Pattern.compile(regex).matcher(password).matches()) {
                    return false;
                }
            } catch (PatternSyntaxException ex) {
                return false;
            }
        }
        return true;
    }

    /** Human-readable bounds for user-facing messages (keeps the historical wording). */
    public static String lengthMessage(Settings.PasswordSettings policy) {
        int min = policy == null ? MIN_BYTES : policy.minLength();
        int max = policy == null ? MAX_BYTES : policy.maxLength();
        return "<red>Password must be between " + min + " and " + max + " bytes.";
    }
}
