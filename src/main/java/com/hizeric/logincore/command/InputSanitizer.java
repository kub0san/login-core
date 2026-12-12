package com.hizeric.logincore.command;

import java.util.regex.Pattern;

/** Dependency-free guards shared by the password commands and the admin status command. */
public final class InputSanitizer {

    // Optional leading "." is the Floodgate Bedrock prefix: those accounts are stored under
    // the prefixed name (".Steve"), so admin/claim lookups must be able to address them (#10).
    private static final Pattern NAME = Pattern.compile("^\\.?[A-Za-z0-9_]{1,16}$");

    private InputSanitizer() {
    }

    /** Backslash-escape tag starts before interpolating text into a MiniMessage-tagged string. */
    public static String escapeMiniMessage(String value) {
        if (value == null) {
            return "";
        }
        // MiniMessage recognises only '<' as a tag start; escaping '>' would leak a literal backslash.
        return value.replace("\\", "\\\\").replace("<", "\\<");
    }

    /** True for C0 controls (CR, LF, NUL, ...) and DEL, which must never reach a command parser. */
    public static boolean hasControlChars(String value) {
        if (value == null) {
            return false;
        }
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character < 0x20 || character == 0x7f) {
                return true;
            }
        }
        return false;
    }

    private static final int MAX_LOG_NAME_LENGTH = 64;

    /**
     * Makes an attacker-controlled name safe for a log line: strips C0 controls
     * (CR/LF/NUL/...) and DEL so it cannot forge extra log lines, and caps length.
     * This is log sanitizing only, not MiniMessage escaping (see {@link #escapeMiniMessage}).
     */
    public static String sanitizeForLog(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder result = new StringBuilder(Math.min(value.length(), MAX_LOG_NAME_LENGTH));
        for (int index = 0; index < value.length() && result.length() < MAX_LOG_NAME_LENGTH; index++) {
            char character = value.charAt(index);
            if (character >= 0x20 && character != 0x7f) {
                result.append(character);
            }
        }
        return result.toString();
    }

    /** Minecraft-style player name: 1..16 letters, digits or underscores. */
    public static boolean validName(String value) {
        return value != null && NAME.matcher(value).matches();
    }
}
