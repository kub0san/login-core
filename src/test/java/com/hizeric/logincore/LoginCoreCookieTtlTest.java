package com.hizeric.logincore;

import com.hizeric.logincore.session.AccountCookie;
import com.hizeric.logincore.session.SessionSettings;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.logging.Logger;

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
        // Production parses security.cookie-ttl via SessionSettings.parseDuration (Settings.from);
        // the former LoginCore.parseCookieTtl duplicate was deleted in #36.
        var fallback = Duration.ofDays(7);
        var logger = Logger.getLogger("LoginCoreCookieTtlTest");
        assertEquals(Duration.ofDays(7), SessionSettings.parseDuration("7d", fallback, logger));
        assertEquals(Duration.ofHours(168), SessionSettings.parseDuration("168h", fallback, logger));
        assertEquals(Duration.ofMinutes(30), SessionSettings.parseDuration("30m", fallback, logger));
        assertEquals(Duration.ofDays(7), SessionSettings.parseDuration("garbage", fallback, logger));
        assertEquals(Duration.ofDays(7), SessionSettings.parseDuration(null, fallback, logger));
    }
}
