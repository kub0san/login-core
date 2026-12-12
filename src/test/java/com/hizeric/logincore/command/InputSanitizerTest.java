package com.hizeric.logincore.command;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InputSanitizerTest {

    @Test
    void escapesMiniMessageMetacharactersWithoutTouchingPlainText() {
        assertEquals("plain message", InputSanitizer.escapeMiniMessage("plain message"));
        assertEquals("\\<red>INJECTED\\</red>", InputSanitizer.escapeMiniMessage("<red>INJECTED</red>"));
        assertEquals("a\\\\b", InputSanitizer.escapeMiniMessage("a\\b"));
        assertEquals("", InputSanitizer.escapeMiniMessage(null));
    }

    @Test
    void detectsControlCharactersButAcceptsOrdinaryPasswords() {
        assertTrue(InputSanitizer.hasControlChars("a\r\nb"));
        assertTrue(InputSanitizer.hasControlChars("nul\0byte"));
        assertFalse(InputSanitizer.hasControlChars("safe_pass-12"));
        assertFalse(InputSanitizer.hasControlChars(null));
    }

    @Test
    void sanitizeForLogStripsControlCharsAndCapsLength() {
        assertEquals("abcd", InputSanitizer.sanitizeForLog("a\r\nb\u0000c\u007fd"));
        assertEquals("forgedline", InputSanitizer.sanitizeForLog("forged\nline"));
        assertEquals("Notch_99", InputSanitizer.sanitizeForLog("Notch_99"));
        assertEquals("", InputSanitizer.sanitizeForLog(null));
        String longName = "x".repeat(200);
        assertEquals(64, InputSanitizer.sanitizeForLog(longName).length());
        assertFalse(InputSanitizer.hasControlChars(InputSanitizer.sanitizeForLog("a\u0001b\nc")));
    }

    @Test
    void acceptsOnlyShortMinecraftNames() {
        assertTrue(InputSanitizer.validName("Notch_99"));
        assertFalse(InputSanitizer.validName(""));
        assertFalse(InputSanitizer.validName("x".repeat(17)));
        assertFalse(InputSanitizer.validName("bad name"));
        assertFalse(InputSanitizer.validName("tag<x>"));
        assertFalse(InputSanitizer.validName(null));
        // Floodgate Bedrock prefix (#10): the prefixed form is the stored account name.
        assertTrue(InputSanitizer.validName(".Steve"));
        assertFalse(InputSanitizer.validName("."));
        assertFalse(InputSanitizer.validName("..Steve"));
    }
}
