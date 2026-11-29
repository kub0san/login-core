package com.hizeric.logincore.handshake;

import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.util.crypto.SignatureData;
import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.mojang.MojangClient;
import com.hizeric.logincore.session.VerifiedSessions;
import com.hizeric.logincore.storage.Storage;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A cancelled or stale storage callback must release the attempt, never disconnect or verify it. */
class PremiumLoginListenerStorageFutureTest {

    private static final String IP = "10.9.0.1";
    private static final String NAME = "FutureGuy";
    private static final UUID UUID_HINT = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1");

    @TempDir
    Path temporaryDirectory;

    @Test
    void cancelledLookupCompletionDoesNotDisconnect() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("storage-future-cancel.db"))) {
            LoginMetrics metrics = new LoginMetrics();
            PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), storage,
                new VerifiedSessions(), null, null, null, metrics);
            EmbeddedChannel channel = new EmbeddedChannel();
            Object attempt = newAttempt("cancel:1", "cancel-channel", channel);
            CompletableFuture<String> storageFuture = new CompletableFuture<>();
            setField(attempt, "storageFuture", storageFuture);
            attempts(listener).put("cancel-channel", attempt);

            invoke(listener, "handleLookupCompletion", attempt,
                null, new CancellationException("channel closed"));

            assertEquals(0, metrics.snapshot().failed(), "a cancelled lookup must not be a login failure");
            assertEquals(0, metrics.snapshot().throttled());
            assertEquals(LoginFlowState.CLOSED, field(attempt, "phase"));
            assertTrue(attempts(listener).isEmpty(), "the cancelled attempt must be released");
            assertTrue(channel.isActive(), "no disconnect packet or close may be scheduled");
        }
    }

    @Test
    void staleLookupCompletionIsANoOp() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("storage-future-stale.db"))) {
            LoginMetrics metrics = new LoginMetrics();
            PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), storage,
                new VerifiedSessions(), null, null, null, metrics);
            EmbeddedChannel channel = new EmbeddedChannel();
            Object attempt = newAttempt("stale:1", "stale-channel", channel);
            // Simulate a completion arriving after closeFuture already removed the attempt.
            attempts(listener).put("stale-channel", attempt);
            attempts(listener).remove("stale-channel");

            invoke(listener, "handleLookupCompletion", attempt, null, null);

            assertEquals(0, metrics.snapshot().failed());
            assertTrue(attempts(listener).isEmpty());
            assertTrue(channel.isActive(), "a stale completion must never disconnect a live channel");
        }
    }

    @Test
    void cancelledSessionCompletionNeverStoresASession() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("session-future-cancel.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            LoginMetrics metrics = new LoginMetrics();
            PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), storage,
                sessions, null, null, null, metrics);
            EmbeddedChannel channel = new EmbeddedChannel();
            Object attempt = newAttempt("session:1", "session-channel", channel);
            setField(attempt, "phase", LoginFlowState.SESSION_CHECK_PENDING);
            setField(attempt, "expectedUuid", UUID_HINT);
            attempts(listener).put("session-channel", attempt);

            MojangClient.SessionResult verified =
                MojangClient.SessionResult.verified(UUID_HINT, NAME);
            invoke(listener, "handleSessionCompletion", attempt, verified,
                new CancellationException("channel closed"));

            assertEquals(0, sessions.size(), "a cancelled session check must not grant auth");
            assertEquals(0, metrics.snapshot().failed());
            assertTrue(attempts(listener).isEmpty());
            assertTrue(channel.isActive());
        }
    }

    @Test
    void staleSessionCompletionNeverStoresASession() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("session-future-stale.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), storage,
                sessions, null, null, null, new LoginMetrics());
            EmbeddedChannel channel = new EmbeddedChannel();
            Object attempt = newAttempt("session-stale:1", "session-stale-channel", channel);
            setField(attempt, "phase", LoginFlowState.SESSION_CHECK_PENDING);
            setField(attempt, "expectedUuid", UUID_HINT);
            attempts(listener).put("session-stale-channel", attempt);
            attempts(listener).remove("session-stale-channel");

            MojangClient.SessionResult verified =
                MojangClient.SessionResult.verified(UUID_HINT, NAME);
            invoke(listener, "handleSessionCompletion", attempt, verified, null);

            assertFalse(sessions.find(NAME, new java.net.InetSocketAddress(IP, 25565)).isPresent());
            assertEquals(0, sessions.size());
            assertTrue(channel.isActive());
        }
    }

    private static Object newAttempt(String connectionId, String channelId, Channel channel) throws Exception {
        Class<?> attemptType = Class.forName("com.hizeric.logincore.handshake.PremiumLoginListener$Attempt");
        Constructor<?> constructor = attemptType.getDeclaredConstructor(String.class, String.class, String.class,
            String.class, UUID.class, SignatureData.class, ClientVersion.class, User.class, Channel.class);
        constructor.setAccessible(true);
        // Callbacks under test exit before touching the user, so a real PacketEvents User is not needed.
        return constructor.newInstance(connectionId, channelId, NAME, IP, UUID_HINT, null,
            ClientVersion.UNKNOWN, null, channel);
    }

    /** Invoke one of the extracted terminal callbacks with a null context where it is irrelevant. */
    private static void invoke(PremiumLoginListener listener, String methodName, Object attempt,
                               Object context, Throwable error) throws Exception {
        Class<?> attemptType = Class.forName("com.hizeric.logincore.handshake.PremiumLoginListener$Attempt");
        Class<?> contextType = methodName.equals("handleLookupCompletion")
            ? Class.forName("com.hizeric.logincore.handshake.PremiumLoginListener$AccountContext")
            : MojangClient.SessionResult.class;
        Method method = PremiumLoginListener.class.getDeclaredMethod(methodName,
            attemptType, contextType, Throwable.class);
        method.setAccessible(true);
        method.invoke(listener, new Object[]{attempt, context, error});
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
