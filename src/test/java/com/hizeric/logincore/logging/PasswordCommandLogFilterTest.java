package com.hizeric.logincore.logging;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PasswordCommandLogFilterTest {

    @Test
    void masksPasswordCommandArgumentsInIssuedCommandLines() {
        assertEquals("Steve issued server command: /login ***",
            PasswordCommandLogFilter.mask("Steve issued server command: /login secret12"));
        assertEquals("Steve issued server command: /register *** ***",
            PasswordCommandLogFilter.mask("Steve issued server command: /register pw-one pw-two"));
        assertEquals("Steve issued server command: /changepassword *** ***",
            PasswordCommandLogFilter.mask("Steve issued server command: /changepassword old new"));
        assertEquals("Steve issued server command: /claim *** ***",
            PasswordCommandLogFilter.mask("Steve issued server command: /claim OldGuy secret12"));
    }

    @Test
    void masksNamespacedPasswordCommandArguments() {
        assertEquals("Steve issued server command: /logincore:login ***",
            PasswordCommandLogFilter.mask("Steve issued server command: /logincore:login secret12"));
        assertEquals("Steve issued server command: /logincore:register *** ***",
            PasswordCommandLogFilter.mask("Steve issued server command: /logincore:register pw-one pw-two"));
        assertEquals("Steve issued server command: /logincore:changepassword *** ***",
            PasswordCommandLogFilter.mask("Steve issued server command: /logincore:changepassword old new"));
        assertEquals("Steve issued server command: /logincore:claim *** ***",
            PasswordCommandLogFilter.mask("Steve issued server command: /logincore:claim OldGuy secret12"));
        assertEquals("Steve issued server command: /Minecraft:Login ***",
            PasswordCommandLogFilter.mask("Steve issued server command: /Minecraft:Login secret12"));
        assertEquals("Steve issued server command: /notlogin secret12",
            PasswordCommandLogFilter.mask("Steve issued server command: /notlogin secret12"),
            "a label that merely contains 'login' must not be treated as a password command");
    }

    @Test
    void leavesOtherLinesUntouchedSoTheyAreNeverDropped() {
        assertEquals("Steve issued server command: /say hello there",
            PasswordCommandLogFilter.mask("Steve issued server command: /say hello there"));
        assertEquals("login-core login verification is active in ENFORCE mode.",
            PasswordCommandLogFilter.mask("login-core login verification is active in ENFORCE mode."));
        assertEquals("Steve issued server command: /logincore status Steve",
            PasswordCommandLogFilter.mask("Steve issued server command: /logincore status Steve"));
        assertEquals("Steve issued server command: /login",
            PasswordCommandLogFilter.mask("Steve issued server command: /login"));
        assertEquals("", PasswordCommandLogFilter.mask(""));
    }
}
