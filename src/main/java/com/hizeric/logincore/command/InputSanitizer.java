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

    /** Minecraft-style player name: 1..16 letters, digits or underscores. */
    public static boolean validName(String value) {
        return value != null && NAME.matcher(value).matches();
    }
}
