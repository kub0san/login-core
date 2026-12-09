package com.hizeric.logincore;

import com.hizeric.logincore.session.AccountCookie;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoginCoreCookieTtlTest {

    @Test
    void verifyAcceptsIssuedTokenAndRejectsTampered() {
        String token = AccountCookie.generate();
        String hash = AccountCookie.hash(token);
        assertTrue(AccountCookie.verify(token, hash));
        assertFalse(AccountCookie.verify(token + "x", hash));
        assertFalse(AccountCookie.verify(null, hash));
        assertFalse(AccountCookie.verify(token, null));
        assertFalse(AccountCookie.verify(" ", hash));
    }

    @Test
    void cookieTtlParsing() {
        assertEquals(Duration.ofDays(7), LoginCore.parseCookieTtl("7d"));
        assertEquals(Duration.ofHours(168), LoginCore.parseCookieTtl("168h"));
        assertEquals(Duration.ofMinutes(30), LoginCore.parseCookieTtl("30m"));
        assertEquals(Duration.ofDays(7), LoginCore.parseCookieTtl("garbage"));
        assertEquals(Duration.ofDays(7), LoginCore.parseCookieTtl(null));
    }
}
