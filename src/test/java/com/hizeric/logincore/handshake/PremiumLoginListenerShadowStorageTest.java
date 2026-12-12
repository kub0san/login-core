package com.hizeric.logincore.handshake;

import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.util.crypto.SignatureData;
import com.github.retrooper.packetevents.wrapper.login.client.WrapperLoginClientLoginStart;
import com.github.retrooper.packetevents.wrapper.login.server.WrapperLoginServerDisconnect;
import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.session.VerifiedSessions;
import com.hizeric.logincore.storage.Storage;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SHADOW pass-through is for Mojang-origin uncertainty only: a storage failure must fail
 * closed even in SHADOW (#40), while a Mojang-origin failure still reinjects.
 */
class PremiumLoginListenerShadowStorageTest {

    private static final String NAME = "ShadowGuy";
    private static final String IP = "127.0.0.1";
    private static final UUID USER_UUID = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1");

    /** The exact shape Storage's SQL thread wraps a failed operation in (QueuedSql). */
    private static final Throwable STORAGE_ERROR = new CompletionException(
        new IllegalStateException("login-core storage operation failed", new SQLException("disk gone")));

    private static PacketEventsTestSupport.FakeApi fakeApi;

    @BeforeAll
    static void installFakePacketEventsApi() {
        fakeApi = PacketEventsTestSupport.install();
    }

    @AfterAll
    static void removeFakePacketEventsApi() {
        PacketEventsTestSupport.uninstall(fakeApi);
    }

    @BeforeEach
    void clearRecordedPackets() {
        fakeApi.sentPackets.clear();
        fakeApi.receivedPackets.clear();
    }

    @TempDir
    Path temporaryDirectory;

    @Test
    void shadowStorageFailureDisconnectsInsteadOfReinjecting() throws Exception {
        assertLookupFailsClosed("shadow-storage", true, STORAGE_ERROR);
    }

    @Test
    void shadowStorageRejectionDisconnectsInsteadOfReinjecting() throws Exception {
        assertLookupFailsClosed("shadow-rejected", true,
            new RejectedExecutionException("login-core storage is closed"));
    }

    @Test
    void shadowMojangOriginFailureStillReinjects() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("shadow-mojang.db"))) {
            LoginMetrics metrics = new LoginMetrics();
            PremiumLoginListener listener = listener(storage, true, metrics);
            EmbeddedChannel channel = new EmbeddedChannel();
            String channelId = channel.id().asLongText();
            Object attempt = newAttempt("shadow-mojang:1", channelId, channel);
            attempts(listener).put(channelId, attempt);

            invokeLookupCompletion(listener, attempt,
                new CompletionException(new RuntimeException("mojang lookup blew up")));

            assertEquals(LoginFlowState.PASSTHROUGH, field(attempt, "phase"),
                "a Mojang-origin failure keeps the SHADOW pass-through");
            assertEquals(1, fakeApi.receivedCount(WrapperLoginClientLoginStart.class));
            assertEquals(0, fakeApi.sentCount(WrapperLoginServerDisconnect.class));
            assertEquals(0, metrics.snapshot().failed());
            assertTrue(attempts(listener).isEmpty());
        }
    }

    @Test
    void enforceStorageFailureStillDisconnects() throws Exception {
        assertLookupFailsClosed("enforce-storage", false, STORAGE_ERROR);
    }

    private void assertLookupFailsClosed(String label, boolean shadow, Throwable error) throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve(label + ".db"))) {
            LoginMetrics metrics = new LoginMetrics();
            PremiumLoginListener listener = listener(storage, shadow, metrics);
            EmbeddedChannel channel = new EmbeddedChannel();
            String channelId = channel.id().asLongText();
            Object attempt = newAttempt(label + ":1", channelId, channel);
            attempts(listener).put(channelId, attempt);

            invokeLookupCompletion(listener, attempt, error);

            assertEquals(LoginFlowState.DISCONNECTED, field(attempt, "phase"),
                "a storage failure must fail closed, never reinject");
            assertEquals(1, fakeApi.sentCount(WrapperLoginServerDisconnect.class));
            assertEquals(0, fakeApi.receivedCount(WrapperLoginClientLoginStart.class),
                "the login must not be reinjected on a storage failure");
            assertEquals(1, metrics.snapshot().failed());
            assertTrue(attempts(listener).isEmpty());
        }
    }

    private PremiumLoginListener listener(Storage storage, boolean shadow, LoginMetrics metrics) {
        TestPlugin plugin = TestPlugin.create();
        if (shadow) {
            plugin.getConfig().set("mode", "SHADOW");
        }
        return new PremiumLoginListener(plugin, storage,
            new VerifiedSessions(), null, null, null, metrics);
    }

    private static Object newAttempt(String connectionId, String channelId, EmbeddedChannel channel)
        throws Exception {
        Class<?> attemptType = Class.forName("com.hizeric.logincore.handshake.PremiumLoginListener$Attempt");
        Constructor<?> constructor = attemptType.getDeclaredConstructor(String.class, String.class, String.class,
            String.class, UUID.class, SignatureData.class, ClientVersion.class, User.class,
            io.netty.channel.Channel.class);
        constructor.setAccessible(true);
        return constructor.newInstance(connectionId, channelId, NAME, IP, USER_UUID, null,
            ClientVersion.V_1_21_11, PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_1_21_11), channel);
    }

    private static void invokeLookupCompletion(PremiumLoginListener listener, Object attempt, Throwable error)
        throws Exception {
        Class<?> attemptType = Class.forName("com.hizeric.logincore.handshake.PremiumLoginListener$Attempt");
        Class<?> contextType = Class.forName("com.hizeric.logincore.handshake.PremiumLoginListener$AccountContext");
        Method method = PremiumLoginListener.class.getDeclaredMethod(
            "handleLookupCompletion", attemptType, contextType, Throwable.class);
        method.setAccessible(true);
        method.invoke(listener, new Object[]{attempt, null, error});
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> attempts(PremiumLoginListener listener) throws Exception {
        Field field = PremiumLoginListener.class.getDeclaredField("attempts");
        field.setAccessible(true);
        return (Map<String, Object>) field.get(listener);
    }

    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}
