package com.hizeric.logincore.handshake;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.util.crypto.SignatureData;
import com.github.retrooper.packetevents.wrapper.login.server.WrapperLoginServerDisconnect;
import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.mojang.MojangClient;
import com.hizeric.logincore.session.VerifiedSessions;
import com.hizeric.logincore.storage.Storage;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.DefaultEventLoop;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.crypto.Cipher;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.security.PublicKey;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Packet-level handling: nothing rejected or out-of-phase may fall through to normal handling. */
class PremiumLoginListenerPacketHandlingTest {

    private static final String NAME = "PremiumGuy";
    private static final String IP = "127.0.0.1";
    private static final UUID USER_UUID = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1");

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
    void invalidLoginStartIsCancelledAndDisconnectedWithoutAttemptOrCapacity() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("invalid-name.db"))) {
            PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), storage,
                new VerifiedSessions(), null, null, null, new LoginMetrics());
            EmbeddedChannel channel = new EmbeddedChannel();
            User user = PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_1_21_11);
            ByteBuf buffer = PacketEventsTestSupport.loginStartBuffer("bad!", USER_UUID);
            PacketReceiveEvent event = PacketEventsTestSupport.fakeEvent(
                channel, user, PacketType.Login.Client.LOGIN_START, buffer);

            listener.onPacketReceive(event);

            assertTrue(event.isCancelled(), "an invalid LOGIN_START must be cancelled");
            assertEquals(1, fakeApi.sentCount(WrapperLoginServerDisconnect.class),
                "an invalid LOGIN_START must be disconnected");
            assertTrue(attempts(listener).isEmpty(), "no attempt may be created");
            assertTrue(activeNames(listener).isEmpty(), "no name capacity may be reserved");
            assertEquals(0, throttle(listener).size(), "no per-IP capacity may be reserved");
            buffer.release();
        }
    }

    @Test
    void loginStartWithNullChannelIsCancelled() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("login-null-channel.db"))) {
            PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), storage,
                new VerifiedSessions(), null, null, null, new LoginMetrics());
            User user = PacketEventsTestSupport.fakeUser(null, ClientVersion.V_1_21_11);
            ByteBuf buffer = PacketEventsTestSupport.loginStartBuffer(NAME, USER_UUID);
            PacketReceiveEvent event = PacketEventsTestSupport.fakeEvent(
                null, user, PacketType.Login.Client.LOGIN_START, buffer);

            listener.onPacketReceive(event);

            assertTrue(event.isCancelled(),
                "a LOGIN_START with no channel must be cancelled, never forwarded (#40)");
            assertEquals(0, fakeApi.sentCount(WrapperLoginServerDisconnect.class),
                "there is no channel to disconnect on");
            assertTrue(attempts(listener).isEmpty(), "no attempt may be created");
            buffer.release();
        }
    }

    @Test
    void loginStartWithInactiveChannelIsCancelled() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("login-inactive-channel.db"))) {
            PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), storage,
                new VerifiedSessions(), null, null, null, new LoginMetrics());
            EmbeddedChannel channel = new EmbeddedChannel();
            channel.close();
            assertTrue(!channel.isActive(), "the channel under test must be inactive");
            User user = PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_1_21_11);
            ByteBuf buffer = PacketEventsTestSupport.loginStartBuffer(NAME, USER_UUID);
            PacketReceiveEvent event = PacketEventsTestSupport.fakeEvent(
                channel, user, PacketType.Login.Client.LOGIN_START, buffer);

            listener.onPacketReceive(event);

            assertTrue(event.isCancelled(),
                "a LOGIN_START on an inactive channel must be cancelled, never forwarded (#40)");
            assertTrue(attempts(listener).isEmpty(), "no attempt may be created");
            buffer.release();
        }
    }

    @Test
    void encryptionResponseWithoutAttemptIsCancelledOnly() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("enc-no-attempt.db"))) {
            PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), storage,
                new VerifiedSessions(), null, null, null, new LoginMetrics());
            EmbeddedChannel channel = new EmbeddedChannel();
            User user = PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_1_21_11);
            ByteBuf buffer = PacketEventsTestSupport.encryptionResponseBuffer(new byte[]{1}, new byte[]{2});
            PacketReceiveEvent event = PacketEventsTestSupport.fakeEvent(
                channel, user, PacketType.Login.Client.ENCRYPTION_RESPONSE, buffer);

            listener.onPacketReceive(event);

            assertTrue(event.isCancelled(), "an encryption response is never forwarded");
            assertEquals(0, fakeApi.sentCount(WrapperLoginServerDisconnect.class),
                "without an attempt there is nothing to disconnect");
            assertTrue(attempts(listener).isEmpty());
            buffer.release();
        }
    }

    @Test
    void encryptionResponseWithNullChannelIsCancelled() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("enc-null-channel.db"))) {
            PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), storage,
                new VerifiedSessions(), null, null, null, new LoginMetrics());
            User user = PacketEventsTestSupport.fakeUser(null, ClientVersion.V_1_21_11);
            ByteBuf buffer = PacketEventsTestSupport.encryptionResponseBuffer(new byte[]{1}, new byte[]{2});
            PacketReceiveEvent event = PacketEventsTestSupport.fakeEvent(
                null, user, PacketType.Login.Client.ENCRYPTION_RESPONSE, buffer);

            listener.onPacketReceive(event);

            assertTrue(event.isCancelled(), "an encryption response is never forwarded");
            buffer.release();
        }
    }

    @Test
    void encryptionResponseInWrongPhaseIsCancelledAndDisconnected() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("enc-wrong-phase.db"))) {
            LoginMetrics metrics = new LoginMetrics();
            PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), storage,
                new VerifiedSessions(), null, null, null, metrics);
            EmbeddedChannel channel = new EmbeddedChannel();
            String channelId = channel.id().asLongText();
            Object attempt = newAttempt("wrong-phase:1", channelId, channel,
                PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_1_21_11));
            // phase stays LOOKUP_PENDING instead of HANDSHAKE_PENDING
            attempts(listener).put(channelId, attempt);
            User user = PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_1_21_11);
            ByteBuf buffer = PacketEventsTestSupport.encryptionResponseBuffer(new byte[]{1}, new byte[]{2});
            PacketReceiveEvent event = PacketEventsTestSupport.fakeEvent(
                channel, user, PacketType.Login.Client.ENCRYPTION_RESPONSE, buffer);

            listener.onPacketReceive(event);

            assertTrue(event.isCancelled(), "an encryption response is never forwarded");
            assertEquals(LoginFlowState.DISCONNECTED, field(attempt, "phase"),
                "an out-of-phase encryption response disconnects its attempt");
            assertTrue(attempts(listener).isEmpty(), "the disconnected attempt is released");
            assertEquals(1, fakeApi.sentCount(WrapperLoginServerDisconnect.class));
            assertEquals(1, metrics.snapshot().failed());
            buffer.release();
        }
    }

    @Test
    void encryptionResponseIsReadSynchronouslyAndSurvivesBufferRelease() throws Exception {
        EncryptionKeys encryptionKeys = new EncryptionKeys();
        byte[] token = encryptionKeys.generateToken();
        byte[] sharedSecret = new byte[16];
        for (int i = 0; i < sharedSecret.length; i++) {
            sharedSecret[i] = (byte) (i + 1);
        }
        byte[] encryptedSecret = rsaEncrypt(encryptionKeys.keyPair().getPublic(), sharedSecret);
        byte[] encryptedToken = rsaEncrypt(encryptionKeys.keyPair().getPublic(), token);

        try (Storage storage = new Storage(temporaryDirectory.resolve("enc-sync-read.db"))) {
            // A real event loop proves the deferred work runs after the ByteBuf is released.
            DefaultEventLoop loop = new DefaultEventLoop();
            EmbeddedChannel delegate = new EmbeddedChannel();
            delegate.pipeline().addLast("splitter", new ChannelInboundHandlerAdapter());
            delegate.pipeline().addLast("prepender", new ChannelOutboundHandlerAdapter());
            CountDownLatch blockerStarted = new CountDownLatch(1);
            CountDownLatch releaseBlocker = new CountDownLatch(1);
            loop.execute(() -> {
                blockerStarted.countDown();
                try {
                    releaseBlocker.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(blockerStarted.await(5, TimeUnit.SECONDS), "the event loop blocker is running");

            Channel channel = (Channel) Proxy.newProxyInstance(
                Channel.class.getClassLoader(), new Class<?>[]{Channel.class},
                (proxy, method, args) -> {
                    if ("eventLoop".equals(method.getName())) {
                        return loop;
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException ex) {
                        throw ex.getCause();
                    }
                });

            java.util.concurrent.ExecutorService neverRuns = new java.util.concurrent.AbstractExecutorService() {
                @Override
                public void execute(Runnable command) {
                    // Drop the session check: its future stays pending, isolating this test to decryption.
                }

                @Override
                public void shutdown() {
                }

                @Override
                public java.util.List<Runnable> shutdownNow() {
                    return java.util.List.of();
                }

                @Override
                public boolean isShutdown() {
                    return false;
                }

                @Override
                public boolean isTerminated() {
                    return false;
                }

                @Override
                public boolean awaitTermination(long timeout, TimeUnit unit) {
                    return true;
                }
            };
            LoginMetrics metrics = new LoginMetrics();
            PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), storage,
                new VerifiedSessions(), new MojangClient(), neverRuns, encryptionKeys, metrics);
            String channelId = delegate.id().asLongText();
            Object attempt = newAttempt("sync-read:1", channelId, channel,
                PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_1_21_11));
            setField(attempt, "phase", LoginFlowState.HANDSHAKE_PENDING);
            setField(attempt, "token", token);
            setField(attempt, "expectedUuid", USER_UUID);
            attempts(listener).put(channelId, attempt);

            ByteBuf buffer = PacketEventsTestSupport.encryptionResponseBuffer(encryptedSecret, encryptedToken);
            PacketReceiveEvent event = PacketEventsTestSupport.fakeEvent(channel,
                PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_1_21_11),
                PacketType.Login.Client.ENCRYPTION_RESPONSE, buffer);
            try {
                listener.onPacketReceive(event);

                assertTrue(event.isCancelled());
                assertEquals(LoginFlowState.HANDSHAKE_PENDING, field(attempt, "phase"),
                    "the deferred work has not run yet");
                buffer.release();
                assertEquals(0, buffer.refCnt(), "the ByteBuf is gone before the deferred work runs");
                releaseBlocker.countDown();

                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                Object phase = field(attempt, "phase");
                while (phase != LoginFlowState.SESSION_CHECK_PENDING
                        && phase != LoginFlowState.DISCONNECTED
                        && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                    phase = field(attempt, "phase");
                }
                assertEquals(LoginFlowState.SESSION_CHECK_PENDING, phase,
                    "the deferred verification uses only the arrays extracted synchronously");
                assertTrue(attempts(listener).containsKey(channelId));
                assertEquals(0, fakeApi.sentCount(WrapperLoginServerDisconnect.class));
                assertTrue(delegate.pipeline().get("logincore-decrypt") != null);
                assertTrue(delegate.pipeline().get("logincore-encrypt") != null);
            } finally {
                releaseBlocker.countDown();
                loop.shutdownGracefully().syncUninterruptibly();
                delegate.finishAndReleaseAll();
            }
        }
    }

    private static byte[] rsaEncrypt(PublicKey publicKey, byte[] data) throws Exception {
        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, publicKey);
        return cipher.doFinal(data);
    }

    private static Object newAttempt(String connectionId, String channelId, Channel channel, User user)
        throws Exception {
        Class<?> attemptType = Class.forName("com.hizeric.logincore.handshake.PremiumLoginListener$Attempt");
        Constructor<?> constructor = attemptType.getDeclaredConstructor(String.class, String.class, String.class,
            String.class, UUID.class, SignatureData.class, ClientVersion.class, User.class, Channel.class);
        constructor.setAccessible(true);
        InetSocketAddress address = new InetSocketAddress(IP, 25565);
        return constructor.newInstance(connectionId, channelId, NAME, address.getAddress().getHostAddress(),
            USER_UUID, null, ClientVersion.V_1_21_11, user, channel);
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
