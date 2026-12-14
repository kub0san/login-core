package com.hizeric.logincore;

import com.hizeric.logincore.mojang.MojangClient;
import com.hizeric.logincore.mojang.RateBudget;
import com.hizeric.logincore.session.VerifiedSessions;
import com.hizeric.logincore.session.VerifiedSessions.VerifiedSession;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.InetAddress;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VerifiedSessionTest {

    private static final UUID PREMIUM_UUID = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1");
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

    @Test
    void premiumUuidIsUsedOnlyWhenEnabledForVerifiedIdentity() {
        VerifiedSession verified = session(MojangClient.SessionResult.verified(PREMIUM_UUID, "Notch"));

        assertEquals(Optional.of(PREMIUM_UUID), verified.playerUuid(true));
        assertTrue(verified.playerUuid(false).isEmpty());
    }

    @Test
    void unverifiedSessionsNeverProvideAnOverrideUuid() {
        VerifiedSession unverified = session(MojangClient.SessionResult.notVerified());

        assertTrue(unverified.playerUuid(true).isEmpty());
        assertTrue(unverified.playerUuid(false).isEmpty());
    }

    @Test
    void secondConnectionSameNameAndIpCannotReplaceLiveSession() {
        VerifiedSessions sessions = new VerifiedSessions();
        VerifiedSession first = session("connection-a", verified());
        VerifiedSession second = session("connection-b", verified());

        assertTrue(sessions.put(first));
        assertFalse(sessions.put(second));
        assertEquals("connection-a", sessions.find("Notch", LOOPBACK).orElseThrow().connectionId());
        assertTrue(sessions.hasLiveAlias("Notch", first.remoteIp()));
    }

    @Test
    void sameNameAndIpWithDifferentUuidsCoexistAndLegacyLookupFailsClosed() {
        VerifiedSessions sessions = new VerifiedSessions();
        UUID otherUuid = UUID.fromString("11111111-2222-3333-4444-555555555555");
        VerifiedSession first = session("connection-a", verified());
        VerifiedSession second = session("connection-b",
            MojangClient.SessionResult.verified(otherUuid, "Notch"));

        assertTrue(sessions.put(first));
        assertTrue(sessions.put(second),
            "a different Mojang UUID at the same name@IP must not collide with the live session (#40)");
        assertEquals("connection-a", sessions.find("Notch", LOOPBACK, PREMIUM_UUID).orElseThrow().connectionId());
        assertEquals("connection-b", sessions.find("Notch", LOOPBACK, otherUuid).orElseThrow().connectionId());
        assertTrue(sessions.find("Notch", LOOPBACK, UUID.randomUUID()).isEmpty(),
            "an unknown final profile UUID must not match any session");
        assertTrue(sessions.find("Notch", LOOPBACK).isEmpty(),
            "legacy name@IP lookup must fail closed when several live sessions are ambiguous");
        assertEquals("connection-b", sessions.consume("Notch", LOOPBACK, otherUuid).orElseThrow().connectionId());
        assertEquals("connection-a", sessions.find("Notch", LOOPBACK).orElseThrow().connectionId(),
            "once the ambiguity is consumed away, the single remaining session resolves again");
    }

    @Test
    void nullRemoteIpUsesSentinelInsteadOfThrowing() {
        VerifiedSessions sessions = new VerifiedSessions();
        VerifiedSession nullIp = new VerifiedSession("connection-null", "Notch", null,
            verified(), Optional.empty(), false, false, false, false, "AUTO");

        assertDoesNotThrow(() -> assertTrue(sessions.put(nullIp)));
        assertTrue(sessions.hasLiveAlias("Notch", RateBudget.GLOBAL_IP_BUCKET));
    }

    @Test
    void passwordOnceSessionsOutliveTheHandoffTtl() throws Exception {
        assertEquals(java.time.Duration.ofSeconds(60), VerifiedSessions.ttlFor(false),
            "auto-login handoffs stay short-lived");
        assertTrue(VerifiedSessions.ttlFor(true).compareTo(java.time.Duration.ofMinutes(10)) >= 0,
            "a password-once handoff must survive the configuration phase and typing the password");

        VerifiedSessions sessions = new VerifiedSessions();
        VerifiedSession passwordOnce = new VerifiedSession("connection-pw", "Notch",
            LOOPBACK.getHostAddress(), verified(), Optional.empty(), true, false, true, false,
            "PASSWORD_ONCE");
        assertTrue(sessions.put(passwordOnce));

        Field byConnection = VerifiedSessions.class.getDeclaredField("byConnection");
        byConnection.setAccessible(true);
        Map<String, Object> entries = (Map<String, Object>) byConnection.get(sessions);
        Object entry = entries.get("connection-pw");
        assertNotNull(entry);
        Field expiresAt = entry.getClass().getDeclaredField("expiresAt");
        expiresAt.setAccessible(true);
        assertTrue(((Instant) expiresAt.get(entry)).isAfter(Instant.now().plusSeconds(90)),
            "the stored entry must outlive the 60s TTL");
    }

    @Test
    void expiredAliasCanBeReplaced() throws Exception {
        VerifiedSessions sessions = new VerifiedSessions();
        VerifiedSession first = session("connection-a", verified());
        VerifiedSession second = session("connection-b", verified());

        assertTrue(sessions.put(first));
        expire(sessions, "connection-a");

        assertTrue(sessions.put(second));
        assertEquals("connection-b", sessions.find("Notch", LOOPBACK).orElseThrow().connectionId());
    }

    @Test
    void expiredSessionCannotBeConsumed() throws Exception {
        VerifiedSessions sessions = new VerifiedSessions();
        VerifiedSession first = session("connection-a", verified());

        assertTrue(sessions.put(first));
        expire(sessions, "connection-a");

        assertTrue(sessions.consume("Notch", LOOPBACK).isEmpty(),
            "an expired session must never be consumed after its TTL");
        assertTrue(sessions.find("Notch", LOOPBACK).isEmpty());
        assertFalse(sessions.hasLiveAlias("Notch", first.remoteIp()));
        assertEquals(0, sessions.size());

        assertTrue(sessions.put(session("connection-b", verified())),
            "a new connection must be able to replace the expired one");
        assertEquals("connection-b", sessions.find("Notch", LOOPBACK).orElseThrow().connectionId());
    }

    @Test
    void consumeIsOneShotAndClearsBothIndexes() {
        VerifiedSessions sessions = new VerifiedSessions();
        VerifiedSession first = session("connection-a", verified());

        assertTrue(sessions.put(first));
        assertEquals(Optional.of(first), sessions.consume("Notch", LOOPBACK));
        assertTrue(sessions.consume("Notch", LOOPBACK).isEmpty());
        assertFalse(sessions.hasLiveAlias("Notch", first.remoteIp()));
        assertEquals(0, sessions.size());
    }

    @Test
    void consumeAfterRemovalReturnsEmpty() {
        VerifiedSessions sessions = new VerifiedSessions();
        VerifiedSession first = session("connection-a", verified());

        assertTrue(sessions.put(first));
        sessions.remove("connection-a");

        assertTrue(sessions.consume("Notch", LOOPBACK).isEmpty());
    }

    private MojangClient.SessionResult verified() {
        return MojangClient.SessionResult.verified(PREMIUM_UUID, "Notch");
    }

    private VerifiedSession session(MojangClient.SessionResult result) {
        return session("connection", result);
    }

    private VerifiedSession session(String connectionId, MojangClient.SessionResult result) {
        return new VerifiedSession(
            connectionId,
            "Notch",
            LOOPBACK.getHostAddress(),
            result,
            Optional.empty(),
            false,
            false,
            false,
            false,
            "AUTO"
        );
    }

    private void expire(VerifiedSessions sessions, String connectionId) throws Exception {
        Field byConnection = VerifiedSessions.class.getDeclaredField("byConnection");
        byConnection.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> entries = (Map<String, Object>) byConnection.get(sessions);
        Object entry = entries.get(connectionId);
        assertNotNull(entry);
        Field session = entry.getClass().getDeclaredField("session");
        session.setAccessible(true);
        var constructor = entry.getClass().getDeclaredConstructor(VerifiedSession.class, Instant.class);
        constructor.setAccessible(true);
        entries.put(connectionId, constructor.newInstance(session.get(entry), Instant.now().minusSeconds(1)));
    }
}
