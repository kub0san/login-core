package com.hizeric.logincore.handshake;

import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.util.crypto.SignatureData;
import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.mojang.MojangClient;
import com.hizeric.logincore.session.VerifiedSessions;
import com.hizeric.logincore.session.VerifiedSessions.VerifiedSession;
import com.hizeric.logincore.storage.Storage;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Reservation and channel-reuse cleanup must stay correct when two LOGIN_STARTs race. */
class PremiumLoginListenerConcurrencyTest {

    private static final String NAME = "SharedName";
    private static final String NORMALIZED = NAME.toLowerCase(java.util.Locale.ROOT);
    private static final String OTHER_NAME = "OtherName";
    private static final String OTHER_NORMALIZED = OTHER_NAME.toLowerCase(java.util.Locale.ROOT);
    private static final String IP_ONE = "10.1.0.1";
    private static final String IP_TWO = "10.2.0.2";

    @TempDir
    Path temporaryDirectory;

    @Test
    void sameNameFromTwoIpsCannotBothReserveCapacity() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("concurrent-name.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            LoginMetrics metrics = new LoginMetrics();
            PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), storage,
                sessions, null, null, null, metrics);

            Object first = newAttempt("first:1", "first-channel", new EmbeddedChannel(), IP_ONE);
            Object second = newAttempt("second:2", "second-channel", new EmbeddedChannel(), IP_TWO);

            assertTrue(invokeReserve(listener, first), "the first IP must be admitted");
            assertEquals(1, activeNames(listener).size());
            assertEquals(1, throttle(listener).count(IP_ONE));

            assertFalse(invokeReserve(listener, second), "a second IP claiming the same name must be throttled");
            assertEquals(1, activeNames(listener).size(), "the rejected name must not displace the admitted one");
            assertTrue(activeNames(listener).contains(NORMALIZED));
            assertEquals(1, throttle(listener).count(IP_ONE), "the admitted IP keeps its slot");
            assertEquals(0, throttle(listener).count(IP_TWO), "the rejected IP must not consume a slot");
            assertEquals(LoginFlowState.DISCONNECTED, field(second, "phase"));
            assertFalse((Boolean) field(second, "nameReserved"));
            assertFalse((Boolean) field(second, "ipCounted"));
            assertEquals(1, metrics.snapshot().throttled());
            assertEquals(0, sessions.size());
        }
    }

    @Test
    void channelReuseCleansUpPreviousAttemptCapacityAndSession() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("channel-reuse.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), storage,
                sessions, null, null, null, new LoginMetrics());
            EmbeddedChannel channel = new EmbeddedChannel();
            String connectionId = "reused:1";
            String channelId = "reused-channel";

            Object old = newAttempt(connectionId, channelId, channel, IP_ONE);
            setField(old, "nameReserved", true);
            setField(old, "ipCounted", true);
            ScheduledFuture<?> timeout = channel.eventLoop().schedule(() -> { }, 60, TimeUnit.SECONDS);
            ScheduledFuture<?> expiry = channel.eventLoop().schedule(() -> { }, 60, TimeUnit.SECONDS);
            setField(old, "timeout", timeout);
            setField(old, "expiry", expiry);
            attempts(listener).put(channelId, old);
            activeNames(listener).add(NORMALIZED);
            assertTrue(throttle(listener).reserve(IP_ONE, NORMALIZED, 2));
            sessions.put(session(connectionId));
            assertTrue(sessions.hasLiveAlias(NAME, IP_ONE));

            Object replacement = newAttempt("reused:2", channelId, channel, IP_ONE);
            invokeChannelReuseCleanup(listener, replacement);

            assertTrue(attempts(listener).isEmpty(), "the overwritten attempt must be removed");
            assertFalse(activeNames(listener).contains(NORMALIZED));
            assertEquals(0, throttle(listener).count(IP_ONE));
            assertEquals(0, throttle(listener).size());
            assertTrue(sessions.find(NAME, new InetSocketAddress(IP_ONE, 25565)).isEmpty());
            assertEquals(0, sessions.size());
            assertTrue(timeout.isCancelled(), "the stale lookup timeout must be cancelled");
            assertTrue(expiry.isCancelled(), "the stale session expiry must be cancelled");
        }
    }

    @Test
    void rejectedIpReserveMustNotStrandTheRejectedName() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("rejected-name.db"))) {
            TestPlugin plugin = TestPlugin.create();
            plugin.getConfig().set("throttle.max-pending-handshakes-per-ip", 1);
            VerifiedSessions sessions = new VerifiedSessions();
            LoginMetrics metrics = new LoginMetrics();
            PremiumLoginListener listener = new PremiumLoginListener(plugin, storage,
                sessions, null, null, null, metrics);

            Object admitted = newAttempt("admitted:1", "admitted-channel", new EmbeddedChannel(), IP_ONE);
            Object rejected = newAttempt("rejected:1", "rejected-channel", new EmbeddedChannel(), IP_ONE,
                OTHER_NAME);

            assertTrue(invokeReserve(listener, admitted), "the first name must be admitted");
            assertFalse(invokeReserve(listener, rejected), "a second name from the same IP must be throttled");

            assertTrue(activeNames(listener).contains(NORMALIZED), "the admitted name must remain reserved");
            assertFalse(activeNames(listener).contains(OTHER_NORMALIZED),
                "the rejected name must not be stranded in activeNames");
            assertFalse((Boolean) field(rejected, "nameReserved"));
            assertFalse((Boolean) field(rejected, "ipCounted"));
            assertEquals(1, throttle(listener).count(IP_ONE));
            assertEquals(LoginFlowState.DISCONNECTED, field(rejected, "phase"));
        }
    }

    private static VerifiedSession session(String connectionId) {
        return new VerifiedSession(connectionId, NAME, IP_ONE,
            MojangClient.SessionResult.verified(UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1"), NAME),
            Optional.empty(), false, false, false, true, "AUTO");
    }

    private static Object newAttempt(String connectionId, String channelId, Channel channel, String ip)
        throws Exception {
        return newAttempt(connectionId, channelId, channel, ip, NAME);
    }

    private static Object newAttempt(String connectionId, String channelId, Channel channel, String ip,
                                     String name) throws Exception {
        Class<?> attemptType = Class.forName("com.hizeric.logincore.handshake.PremiumLoginListener$Attempt");
        Constructor<?> constructor = attemptType.getDeclaredConstructor(String.class, String.class, String.class,
            String.class, UUID.class, SignatureData.class, ClientVersion.class, User.class, Channel.class);
        constructor.setAccessible(true);
        // disconnect() catches the NPE from the null user; a real User needs a live PacketEvents API.
        return constructor.newInstance(connectionId, channelId, name, ip, null, null,
            ClientVersion.UNKNOWN, null, channel);
    }

    private static boolean invokeReserve(PremiumLoginListener listener, Object attempt) throws Exception {
        Class<?> attemptType = Class.forName("com.hizeric.logincore.handshake.PremiumLoginListener$Attempt");
        Method method = PremiumLoginListener.class.getDeclaredMethod("reserveCapacity", attemptType);
        method.setAccessible(true);
        return (Boolean) method.invoke(listener, attempt);
    }

    /** Invoke the production C2 guard used by handleLoginStart, not a copy of it. */
    private static void invokeChannelReuseCleanup(PremiumLoginListener listener, Object attempt) throws Exception {
        Method method = PremiumLoginListener.class.getDeclaredMethod("cleanupReusedChannel",
            Class.forName("com.hizeric.logincore.handshake.PremiumLoginListener$Attempt"));
        method.setAccessible(true);
        method.invoke(listener, attempt);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> attempts(PremiumLoginListener listener) throws Exception {
        Field field = PremiumLoginListener.class.getDeclaredField("attempts");
        field.setAccessible(true);
        return (Map<String, Object>) field.get(listener);
    }

    @SuppressWarnings("unchecked")
    private static Set<String> activeNames(PremiumLoginListener listener) throws Exception {
        Field field = PremiumLoginListener.class.getDeclaredField("activeNames");
        field.setAccessible(true);
        return (Set<String>) field.get(listener);
    }

    private static PendingHandshakeThrottle throttle(PremiumLoginListener listener) throws Exception {
        Field field = PremiumLoginListener.class.getDeclaredField("pendingByIp");
        field.setAccessible(true);
        return (PendingHandshakeThrottle) field.get(listener);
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
