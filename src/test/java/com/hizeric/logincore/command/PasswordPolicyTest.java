package com.hizeric.logincore.command;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PasswordPolicyTest {

    @Test
    void nullAndEmptyPasswordsAreRejected() {
        assertFalse(PasswordPolicy.valid(null));
        assertFalse(PasswordPolicy.valid(""));
    }

    @Test
    void blankPasswordsAreRejected() {
        assertFalse(PasswordPolicy.valid("      "), "six spaces are 6 bytes but still blank");
        assertFalse(PasswordPolicy.valid("\t\t\t\t\t\t"), "tab-only passwords are blank");
        assertFalse(PasswordPolicy.valid(" \t  \t "), "mixed whitespace is blank");
    }

    @Test
    void sixByteMinimumIsAccepted() {
        assertTrue(PasswordPolicy.valid("secret"));
        assertTrue(PasswordPolicy.valid("123456"));
        assertFalse(PasswordPolicy.valid("12345"));
    }

    @Test
    void byteLengthBoundsAre72Inclusive() {
        assertTrue(PasswordPolicy.valid("a".repeat(72)));
        assertFalse(PasswordPolicy.valid("a".repeat(73)));
    }

    @Test
    void unicodePasswordsAreMeasuredInUtf8Bytes() {
        // Three 2-byte characters: 3 chars but 6 UTF-8 bytes, so the minimum is met on bytes.
        String threeAccents = "ééé";
        assertEqualsBytes(6, threeAccents);
        assertTrue(PasswordPolicy.valid(threeAccents));
        assertTrue(PasswordPolicy.valid("pässwörd"));
        assertTrue(PasswordPolicy.valid("é".repeat(36)), "36 two-byte chars are exactly 72 bytes");
        assertFalse(PasswordPolicy.valid("é".repeat(37)), "37 two-byte chars are 74 bytes");
    }

    @Test
    void surroundingSpacesDoNotMakeANonBlankPasswordBlank() {
        assertTrue(PasswordPolicy.valid("  ab  "), "non-whitespace content keeps the password valid");
    }

    @Test
    void settingsPolicyRejectsForbiddenCaseInsensitivelyAndAppliesRegex() {
        var policy = new com.hizeric.logincore.config.Settings.PasswordSettings(
            6, 72, java.util.List.of("password", "123456", "qwerty"), "");
        assertFalse(PasswordPolicy.valid("PASSWORD", policy));
        assertFalse(PasswordPolicy.valid("123456", policy));
        assertTrue(PasswordPolicy.valid("password1", policy), "exact match only, not substring");
        assertTrue(PasswordPolicy.valid("secret12", policy));

        var regexPolicy = new com.hizeric.logincore.config.Settings.PasswordSettings(
            6, 72, java.util.List.of(), "[A-Za-z0-9]+");
        assertTrue(PasswordPolicy.valid("abc123", regexPolicy));
        assertFalse(PasswordPolicy.valid("abc 123!", regexPolicy), "full match is required");
    }

    @Test
    void settingsPolicyUsesConfiguredByteBounds() {
        var policy = new com.hizeric.logincore.config.Settings.PasswordSettings(
            10, 20, java.util.List.of(), "");
        assertFalse(PasswordPolicy.valid("secret12", policy));
        assertTrue(PasswordPolicy.valid("secret1234", policy));
        assertFalse(PasswordPolicy.valid("x".repeat(21), policy));
    }

    private static void assertEqualsBytes(int expected, String password) {
        assertEquals(expected, password.getBytes(StandardCharsets.UTF_8).length);
    }
}
