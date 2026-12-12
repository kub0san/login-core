package com.hizeric.logincore.handshake;

import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.util.crypto.SignatureData;
import com.github.retrooper.packetevents.wrapper.login.client.WrapperLoginClientLoginStart;
import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.mojang.MojangClient;
import com.hizeric.logincore.session.VerifiedSessions;
import com.hizeric.logincore.storage.Storage;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A spoofed UUID hint cannot claim a premium name when the session server says NOT_VERIFIED. */
class PremiumSessionVerificationTest {

    private static final String IP = "127.0.0.1";
    private static final String NAME = "PremiumGuy";
    private static final UUID PREMIUM_UUID = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1");

    private static PacketEventsTestSupport.FakeApi fakeApi;

    @BeforeAll
    static void installFakePacketEventsApi() {
        fakeApi = PacketEventsTestSupport.install();
    }

    @AfterAll
    static void removeFakePacketEventsApi() {
        PacketEventsTestSupport.uninstall(fakeApi);
    }

    @TempDir
    Path temporaryDirectory;

    @Test
    void notVerifiedSessionRejectsSpoofedPremiumIdentity() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("premium-session.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            LoginMetrics metrics = new LoginMetrics();
            PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), storage,
                sessions, null, null, null, metrics);
            EmbeddedChannel channel = new EmbeddedChannel();
            String connectionId = "channel-1:123";
            String channelId = "channel-1";

            Object attempt = newAttempt(connectionId, channelId, channel, PREMIUM_UUID);
            setField(attempt, "phase", LoginFlowState.SESSION_CHECK_PENDING);
            setField(attempt, "expectedUuid", PREMIUM_UUID);
            attempts(listener).put(channelId, attempt);

            // UUID and canonical name match; NOT_VERIFIED is the sole rejection reason.
            MojangClient.SessionResult result = new MojangClient.SessionResult(
                MojangClient.SessionStatus.NOT_VERIFIED, PREMIUM_UUID, NAME, "not-verified");
            invokeCompleteSessionVerification(listener, attempt, result);

            assertEquals(0, sessions.size(), "an unverified session must never be stored");
            assertTrue(sessions.find(NAME, new InetSocketAddress(IP, 25565)).isEmpty());
            assertTrue(attempts(listener).isEmpty(), "the rejected attempt must be released");
            assertEquals(LoginFlowState.DISCONNECTED, field(attempt, "phase"));
            assertEquals(1, metrics.snapshot().failed(), "NOT_VERIFIED counts as a verification failure");
        }
    }

    @Test
    void caseVariantCanonicalNameIsAccepted() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("canonical-case.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), storage,
                sessions, null, null, null, new LoginMetrics());
            EmbeddedChannel channel = new EmbeddedChannel();
            Object attempt = newAttempt("canonical-case:1", "canonical-case-channel", channel, PREMIUM_UUID);
            setField(attempt, "phase", LoginFlowState.SESSION_CHECK_PENDING);
            setField(attempt, "expectedUuid", PREMIUM_UUID);
            setField(attempt, "user",
                PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_1_21_11));
            attempts(listener).put("canonical-case-channel", attempt);

            String canonical = NAME.toLowerCase(Locale.ROOT);
            invokeCompleteSessionVerification(listener, attempt,
                MojangClient.SessionResult.verified(PREMIUM_UUID, canonical));

            assertEquals(1, sessions.size(), "a case-variant canonical name must be accepted");
            assertTrue(sessions.find(NAME, new InetSocketAddress(IP, 25565)).isPresent());
            assertEquals(LoginFlowState.REINJECTED, field(attempt, "phase"));
            assertTrue(attempts(listener).containsKey("canonical-case-channel"),
                "an accepted attempt stays pending until auth consumes it");
            WrapperLoginClientLoginStart reinjected = fakeApi.receivedPackets.stream()
                .filter(WrapperLoginClientLoginStart.class::isInstance)
                .map(WrapperLoginClientLoginStart.class::cast)
                .reduce((first, second) -> second)
                .orElseThrow(() -> new AssertionError("the verified login is reinjected with the canonical name"));
            assertEquals(canonical, reinjected.getUsername());
        }
    }

    @Test
    void invalidExistingAccountPolicyFallsBackToRequirePasswordOnce() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("policy-fallback.db"))) {
            TestPlugin plugin = TestPlugin.create();
            plugin.getConfig().set("existing-account-policy", "BOGUS_VALUE");
            VerifiedSessions sessions = new VerifiedSessions();
            PremiumLoginListener listener = new PremiumLoginListener(plugin, storage,
                sessions, null, null, null, new LoginMetrics());
            EmbeddedChannel channel = new EmbeddedChannel();
            Object attempt = newAttempt("policy:1", "policy-channel", channel, PREMIUM_UUID);
            setField(attempt, "phase", LoginFlowState.SESSION_CHECK_PENDING);
            setField(attempt, "expectedUuid", PREMIUM_UUID);
            setField(attempt, "registeredBeforeLogin", true);
            setField(attempt, "user",
                PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_1_21_11));
            attempts(listener).put("policy-channel", attempt);

            List<String> warnings = new CopyOnWriteArrayList<>();
            Handler capture = new Handler() {
                @Override
                public void publish(LogRecord record) {
                    if (record.getLevel() == Level.WARNING) {
                        warnings.add(record.getMessage());
                    }
                }

                @Override
                public void flush() {
                }

                @Override
                public void close() {
                }
            };
            plugin.getLogger().addHandler(capture);
            try {
                invokeCompleteSessionVerification(listener, attempt,
                    MojangClient.SessionResult.verified(PREMIUM_UUID, NAME));
            } finally {
                plugin.getLogger().removeHandler(capture);
            }

            VerifiedSessions.VerifiedSession session = sessions
                .find(NAME, new InetSocketAddress(IP, 25565))
                .orElseThrow(() -> new AssertionError("the verified session is stored"));
            assertTrue(session.requiresPasswordOnce(),
                "an invalid policy falls back to REQUIRE_PASSWORD_ONCE");
            assertFalse(session.autoLogin());
            assertEquals("PASSWORD_ONCE", session.linkSource());
            assertTrue(warnings.stream().anyMatch(message -> message.contains("existing-account-policy")),
                "the invalid policy warns: " + warnings);
        }
    }

    @Test
    void secondVerifiedSessionLogsIpBelowWarning() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("second-session-ip.db"))) {
            TestPlugin plugin = TestPlugin.create();
            VerifiedSessions sessions = new VerifiedSessions();
            assertTrue(sessions.put(new VerifiedSessions.VerifiedSession("first:1", NAME, IP,
                MojangClient.SessionResult.verified(PREMIUM_UUID, NAME), java.util.Optional.empty(),
                false, false, false, true, "AUTO")));
            PremiumLoginListener listener = new PremiumLoginListener(plugin, storage,
                sessions, null, null, null, new LoginMetrics());
            EmbeddedChannel channel = new EmbeddedChannel();
            Object attempt = newAttempt("second:1", "second-channel", channel, PREMIUM_UUID);
            setField(attempt, "phase", LoginFlowState.SESSION_CHECK_PENDING);
            setField(attempt, "expectedUuid", PREMIUM_UUID);
            attempts(listener).put("second-channel", attempt);

            List<LogRecord> records = new CopyOnWriteArrayList<>();
            Handler capture = new Handler() {
                @Override public void publish(LogRecord record) { records.add(record); }
                @Override public void flush() { }
                @Override public void close() { }
            };
            plugin.getLogger().addHandler(capture);
            Level previousLevel = plugin.getLogger().getLevel();
            plugin.getLogger().setLevel(Level.ALL);
            try {
                invokeCompleteSessionVerification(listener, attempt,
                    MojangClient.SessionResult.verified(PREMIUM_UUID, NAME));
            } finally {
                plugin.getLogger().setLevel(previousLevel);
                plugin.getLogger().removeHandler(capture);
            }

            assertEquals(1, sessions.size(), "the second session must still be refused");
            assertTrue(records.stream().noneMatch(record ->
                    record.getLevel().intValue() >= Level.WARNING.intValue()
                        && record.getMessage() != null && record.getMessage().contains(IP)),
                "no WARNING+ record may carry the remote IP: " + records.stream()
                    .map(LogRecord::getMessage).toList());
            assertTrue(records.stream().anyMatch(record ->
                    record.getLevel().intValue() < Level.INFO.intValue()
                        && record.getMessage() != null && record.getMessage().contains(IP)),
                "the IP belongs only on a below-INFO (fine) record: " + records.stream()
                    .map(LogRecord::getMessage).toList());
        }
    }

    @Test
    void nullCanonicalNameIsRejected() throws Exception {
        assertCanonicalNameMismatch(new MojangClient.SessionResult(
            MojangClient.SessionStatus.VERIFIED, PREMIUM_UUID, null, null));
    }

    private void assertCanonicalNameMismatch(MojangClient.SessionResult result) throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("canonical-name.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), storage,
                sessions, null, null, null, new LoginMetrics());
            EmbeddedChannel channel = new EmbeddedChannel();
            Object attempt = newAttempt("canonical:1", "canonical-channel", channel, PREMIUM_UUID);
            setField(attempt, "phase", LoginFlowState.SESSION_CHECK_PENDING);
            setField(attempt, "expectedUuid", PREMIUM_UUID);
            attempts(listener).put("canonical-channel", attempt);

            invokeCompleteSessionVerification(listener, attempt, result);

            assertEquals(0, sessions.size(), "a missing canonical name may not be accepted");
            assertTrue(attempts(listener).isEmpty());
            assertEquals(LoginFlowState.DISCONNECTED, field(attempt, "phase"));
        }
    }

    private static Object newAttempt(String connectionId, String channelId, Channel channel, UUID uuidHint)
        throws Exception {
        Class<?> attemptType = Class.forName("com.hizeric.logincore.handshake.PremiumLoginListener$Attempt");
        Constructor<?> constructor = attemptType.getDeclaredConstructor(String.class, String.class, String.class,
            String.class, UUID.class, SignatureData.class, ClientVersion.class, User.class, Channel.class);
        constructor.setAccessible(true);
        // disconnect() catches the NPE from the null user; creating a real User needs a live PacketEvents API.
        return constructor.newInstance(connectionId, channelId, NAME, IP, uuidHint, null,
            ClientVersion.UNKNOWN, null, channel);
    }

    private static void invokeCompleteSessionVerification(PremiumLoginListener listener, Object attempt,
                                                          MojangClient.SessionResult result) throws Exception {
        Class<?> attemptType = Class.forName("com.hizeric.logincore.handshake.PremiumLoginListener$Attempt");
        Method method = PremiumLoginListener.class.getDeclaredMethod("completeSessionVerification",
            attemptType, MojangClient.SessionResult.class);
        method.setAccessible(true);
        method.invoke(listener, attempt, result);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> attempts(PremiumLoginListener listener) throws Exception {
        Field field = PremiumLoginListener.class.getDeclaredField("attempts");
        field.setAccessible(true);
        return (Map<String, Object>) field.get(listener);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}
