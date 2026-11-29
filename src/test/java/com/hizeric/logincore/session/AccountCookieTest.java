package com.hizeric.logincore.session;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AccountCookieTest {

    @Test
    void encodeDecodeRoundTrip() {
        String token = "6f2c67e0-6a0e-4d3b-9b55-04c3f1a2d8e7";
        byte[] encoded = AccountCookie.encode(token);

        assertArrayEquals(token.getBytes(StandardCharsets.UTF_8), encoded);
        assertEquals(token, AccountCookie.decode(encoded));
    }

    @Test
    void encodeDecodeRoundTripMultibyte() {
        String token = "tökén-🪙";
        byte[] encoded = AccountCookie.encode(token);

        assertArrayEquals(token.getBytes(StandardCharsets.UTF_8), encoded);
        assertEquals(token, AccountCookie.decode(encoded));
    }

    @Test
    void generateMintsDistinctHighEntropyBase64UrlTokens() {
        String first = AccountCookie.generate();
        String second = AccountCookie.generate();

        assertNotEquals(first, second);
        assertTrue(first.matches("[A-Za-z0-9_-]+"), first);
        assertTrue(java.util.Base64.getUrlDecoder().decode(first).length >= 32);
    }

    @Test
    void hashIsAStableSha256HexDigest() {
        String token = "raw-token";

        String digest = AccountCookie.hash(token);

        assertEquals(digest, AccountCookie.hash(token));
        assertTrue(digest.matches("[0-9a-f]{64}"), digest);
        assertNotEquals(token, digest);
        assertNull(AccountCookie.hash(null));
        assertNull(AccountCookie.hash(""));
    }

    @Test
    void decodeHandlesNullAndEmpty() {
        assertNull(AccountCookie.decode(null));
        assertNull(AccountCookie.decode(new byte[0]));
    }

    @Test
    void encodeHandlesNullAndEmpty() {
        assertNull(AccountCookie.encode(null));
        assertArrayEquals(new byte[0], AccountCookie.encode(""));
        assertNull(AccountCookie.decode(AccountCookie.encode("")));
    }
}