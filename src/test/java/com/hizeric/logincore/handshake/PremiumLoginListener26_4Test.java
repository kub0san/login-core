package com.hizeric.logincore.handshake;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.util.crypto.SignatureData;
import com.github.retrooper.packetevents.wrapper.login.server.WrapperLoginServerApplyOptions;
import com.github.retrooper.packetevents.wrapper.login.server.WrapperLoginServerDisconnect;
import com.github.retrooper.packetevents.wrapper.login.server.WrapperLoginServerEncryptionRequest;
import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.bedrock.BedrockSettings;
import com.hizeric.logincore.bedrock.BedrockSupport;
import com.hizeric.logincore.mojang.LookupResult;
import com.hizeric.logincore.mojang.MojangClient;
import com.hizeric.logincore.session.VerifiedSessions;
import com.hizeric.logincore.storage.Storage;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 26.4 key exchange wiring: routing, signature check, options acknowledgement and grant ordering. */
class PremiumLoginListener26_4Test {

    private static final String NAME = "PremiumGuy";
    private static final String IP = "127.0.0.1";
    private static final UUID PREMIUM_UUID = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1");
    private static final int PROTOCOL = HandshakeProtocol.FIRST_MODERN_PROTOCOL;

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

    @Test
    void effectiveProtocolPrefersTheRawHandshakeOverClientVersion() {
        EmbeddedChannel channel = new EmbeddedChannel();

        assertEquals(778, PremiumLoginListener.effectiveProtocol(channel, ClientVersion.V_26_4));

        channel.attr(PremiumLoginListener.HANDSHAKE_PROTOCOL).set(779);
        assertEquals(779, PremiumLoginListener.effectiveProtocol(channel, ClientVersion.V_26_4));
        channel.finishAndReleaseAll();
    }

    @Test
    void unsupportedVersionIsKickedWithVersionMessage() throws Exception {
        TestPlugin plugin = TestPlugin.create();
        plugin.getConfig().set("messages.version-unsupported", "<red>marker-version-unsupported");
        PremiumLoginListener listener = new PremiumLoginListener(plugin, null, new VerifiedSessions(), null, null,
            null, new LoginMetrics(), BedrockSupport.DISABLED, BedrockSettings.disabled(), () -> 777);
        EmbeddedChannel channel = new EmbeddedChannel();
        User user = PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_26_4);
        Object attempt = newAttempt(channel.id().asLongText(), channel, user, ClientVersion.V_26_4);
        setField(attempt, "expectedUuid", PREMIUM_UUID);
        attempts(listener).put(channel.id().asLongText(), attempt);

        invokeBeginHandshake(listener, attempt);

        assertEquals(LoginFlowState.DISCONNECTED, field(attempt, "phase"));
        assertTrue(attempts(listener).isEmpty());
        WrapperLoginServerDisconnect disconnect = only(fakeApi.sentPackets, WrapperLoginServerDisconnect.class);
        String reason = PlainTextComponentSerializer.plainText().serialize(disconnect.getReason());
        assertTrue(reason.contains("marker-version-unsupported"),
            "the version-unsupported message key is used: " + reason);
        channel.finishAndReleaseAll();
    }

    @Test
    void modernHandshakeSendsAnX25519KeyPacket() throws Exception {
        PremiumLoginListener listener = listener(() -> PROTOCOL, null, null);
        EmbeddedChannel channel = new EmbeddedChannel();
        User user = PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_26_4);
        Object attempt = newAttempt(channel.id().asLongText(), channel, user, ClientVersion.V_26_4);
        setField(attempt, "expectedUuid", PREMIUM_UUID);
        attempts(listener).put(channel.id().asLongText(), attempt);

        invokeBeginHandshake(listener, attempt);

        WrapperLoginServerEncryptionRequest request =
            only(fakeApi.sentPackets, WrapperLoginServerEncryptionRequest.class);
        assertEquals("server", request.getServerId());
        assertEquals(SessionKeyExchange.SERVER_ID, request.getServerId());
        assertNotNull(SessionKeyExchange.parseKey(request.getPublicKeyBytes()),
            "the packet carries a valid X25519 key, not RSA");
        assertEquals(LoginFlowState.HANDSHAKE_PENDING, field(attempt, "phase"));
        channel.finishAndReleaseAll();
    }

    @Test
    void validModernKeyResponseReachesSessionCheck() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();
        User user = PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_26_4);
        KeyPair serverPair = SessionKeyExchange.newKeyPair();
        long salt = 4242L;
        Object attempt = modernAttempt(channel, user, serverPair, salt, LoginFlowState.HANDSHAKE_PENDING);
        PremiumLoginListener listener = listener(() -> PROTOCOL, new MojangClient(), neverRuns());
        attempts(listener).put(channel.id().asLongText(), attempt);

        KeyPair clientPair = SessionKeyExchange.newKeyPair();
        SessionKeyExchange.SessionKeys clientKeys = clientKeys(serverPair, clientPair, salt);
        ByteBuf buffer = PacketEventsTestSupport.modernKeyResponseBuffer(
            clientPair.getPublic().getEncoded(), clientKeys.integritySignature());
        PacketReceiveEvent event = PacketEventsTestSupport.fakeEvent(channel, user,
            PacketType.Login.Client.ENCRYPTION_RESPONSE, buffer, ServerVersion.V_26_4);

        listener.onPacketReceive(event);

        assertTrue(event.isCancelled(), "a key response is never forwarded");
        assertEquals(LoginFlowState.SESSION_CHECK_PENDING, field(attempt, "phase"),
            "a valid integrity signature reaches the Mojang session check");
        assertEquals(0, fakeApi.sentCount(WrapperLoginServerDisconnect.class));
        buffer.release();
        channel.finishAndReleaseAll();
    }

    @Test
    void wrongModernSignatureIsRejectedBeforeMojang() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();
        User user = PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_26_4);
        KeyPair serverPair = SessionKeyExchange.newKeyPair();
        Object attempt = modernAttempt(channel, user, serverPair, 7L, LoginFlowState.HANDSHAKE_PENDING);
        PremiumLoginListener listener = listener(() -> PROTOCOL, new MojangClient(), neverRuns());
        attempts(listener).put(channel.id().asLongText(), attempt);

        KeyPair clientPair = SessionKeyExchange.newKeyPair();
        ByteBuf buffer = PacketEventsTestSupport.modernKeyResponseBuffer(
            clientPair.getPublic().getEncoded(), new byte[32]);
        PacketReceiveEvent event = PacketEventsTestSupport.fakeEvent(channel, user,
            PacketType.Login.Client.ENCRYPTION_RESPONSE, buffer, ServerVersion.V_26_4);

        listener.onPacketReceive(event);

        assertTrue(event.isCancelled());
        assertEquals(LoginFlowState.DISCONNECTED, field(attempt, "phase"));
        assertEquals(1, fakeApi.sentCount(WrapperLoginServerDisconnect.class));
        buffer.release();
        channel.finishAndReleaseAll();
    }

    @Test
    void sessionIsGrantedOnlyAfterOptionsApplied() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addLast("splitter", new ChannelInboundHandlerAdapter());
        channel.pipeline().addLast("prepender", new ChannelOutboundHandlerAdapter());
        User user = PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_26_4);
        VerifiedSessions sessions = new VerifiedSessions();
        PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), null, sessions,
            null, null, null, new LoginMetrics(), BedrockSupport.DISABLED, BedrockSettings.disabled(),
            () -> PROTOCOL);
        Object attempt = modernAttempt(channel, user, SessionKeyExchange.newKeyPair(), 11L,
            LoginFlowState.SESSION_CHECK_PENDING);
        setField(attempt, "expectedUuid", PREMIUM_UUID);
        attempts(listener).put(channel.id().asLongText(), attempt);

        invokeCompleteSessionVerification(listener, attempt,
            MojangClient.SessionResult.verified(PREMIUM_UUID, NAME));

        assertEquals(LoginFlowState.APPLYING_OPTIONS, field(attempt, "phase"));
        assertEquals(1, fakeApi.sentCount(WrapperLoginServerApplyOptions.class),
            "the server requests encryption options");
        assertEquals(0, sessions.size(), "nothing is granted before the client acknowledges");

        PacketReceiveEvent ack = PacketEventsTestSupport.fakeEvent(channel, user,
            PacketType.Login.Client.OPTIONS_APPLIED, Unpooled.buffer(), ServerVersion.V_26_4);
        listener.onPacketReceive(ack);

        assertTrue(ack.isCancelled(), "our own options ack is consumed");
        assertNotNull(channel.pipeline().get("logincore-decrypt"));
        assertNotNull(channel.pipeline().get("logincore-encrypt"));
        assertEquals(LoginFlowState.REINJECTED, field(attempt, "phase"));
        assertEquals(1, sessions.size(), "the verified session is granted after the ack");
        assertEquals(1, fakeApi.receivedCount(
            com.github.retrooper.packetevents.wrapper.login.client.WrapperLoginClientLoginStart.class),
            "the login start is reinjected");
        channel.finishAndReleaseAll();
    }

    @Test
    void earlyOptionsAppliedIsRejected() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();
        User user = PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_26_4);
        PremiumLoginListener listener = listener(() -> PROTOCOL, null, null);
        Object attempt = newAttempt(channel.id().asLongText(), channel, user, ClientVersion.V_26_4);
        setField(attempt, "phase", LoginFlowState.SESSION_CHECK_PENDING);
        attempts(listener).put(channel.id().asLongText(), attempt);

        PacketReceiveEvent event = PacketEventsTestSupport.fakeEvent(channel, user,
            PacketType.Login.Client.OPTIONS_APPLIED, Unpooled.buffer(), ServerVersion.V_26_4);
        listener.onPacketReceive(event);

        assertTrue(event.isCancelled());
        assertEquals(LoginFlowState.DISCONNECTED, field(attempt, "phase"));
        assertEquals(1, fakeApi.sentCount(WrapperLoginServerDisconnect.class));
        channel.finishAndReleaseAll();
    }

    @Test
    void strayOptionsAppliedAfterReinjectionIsForwarded() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();
        User user = PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_26_4);
        PremiumLoginListener listener = listener(() -> PROTOCOL, null, null);
        Object attempt = newAttempt(channel.id().asLongText(), channel, user, ClientVersion.V_26_4);
        setField(attempt, "phase", LoginFlowState.REINJECTED);
        attempts(listener).put(channel.id().asLongText(), attempt);

        PacketReceiveEvent event = PacketEventsTestSupport.fakeEvent(channel, user,
            PacketType.Login.Client.OPTIONS_APPLIED, Unpooled.buffer(), ServerVersion.V_26_4);
        listener.onPacketReceive(event);

        assertFalse(event.isCancelled(), "a post-handshake ack is not ours to cancel");
        assertEquals(0, fakeApi.sentCount(WrapperLoginServerDisconnect.class));
        assertEquals(LoginFlowState.REINJECTED, field(attempt, "phase"));
        channel.finishAndReleaseAll();
    }

    @Test
    void cipherInstallFailureClosesTheChannelWithoutAPlaintextDisconnect() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();
        User user = PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_26_4);
        PremiumLoginListener listener = listener(() -> PROTOCOL, null, null);
        Object attempt = modernAttempt(channel, user, SessionKeyExchange.newKeyPair(), 5L,
            LoginFlowState.APPLYING_OPTIONS);
        attempts(listener).put(channel.id().asLongText(), attempt);

        PacketReceiveEvent event = PacketEventsTestSupport.fakeEvent(channel, user,
            PacketType.Login.Client.OPTIONS_APPLIED, Unpooled.buffer(), ServerVersion.V_26_4);
        listener.onPacketReceive(event);

        assertTrue(event.isCancelled());
        assertFalse(channel.isActive(), "a failed install closes the channel");
        assertEquals(0, fakeApi.sentCount(WrapperLoginServerDisconnect.class),
            "no plaintext disconnect after the client switched to encryption");
    }

    @Test
    void timeoutWhileWaitingForOptionsAppliedReleasesTheAttempt() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addLast("splitter", new ChannelInboundHandlerAdapter());
        channel.pipeline().addLast("prepender", new ChannelOutboundHandlerAdapter());
        User user = PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_26_4);
        PremiumLoginListener listener = listener(() -> PROTOCOL, null, null);
        Object attempt = modernAttempt(channel, user, SessionKeyExchange.newKeyPair(), 13L,
            LoginFlowState.SESSION_CHECK_PENDING);
        setField(attempt, "expectedUuid", PREMIUM_UUID);
        attempts(listener).put(channel.id().asLongText(), attempt);
        invokeCompleteSessionVerification(listener, attempt,
            MojangClient.SessionResult.verified(PREMIUM_UUID, NAME));
        assertEquals(LoginFlowState.APPLYING_OPTIONS, field(attempt, "phase"));

        channel.advanceTimeBy(5, TimeUnit.SECONDS);
        channel.runScheduledPendingTasks();

        assertEquals(LoginFlowState.DISCONNECTED, field(attempt, "phase"));
        assertEquals(null, channel.pipeline().get("logincore-decrypt"),
            "a timeout must never install ciphers");
        assertEquals(1, fakeApi.sentCount(WrapperLoginServerDisconnect.class));
        channel.finishAndReleaseAll();
    }

    private static PremiumLoginListener listener(IntSupplier serverProtocol, MojangClient mojang,
                                                 ExecutorService workers) {
        return new PremiumLoginListener(TestPlugin.create(), null, new VerifiedSessions(), mojang, workers,
            null, new LoginMetrics(), BedrockSupport.DISABLED, BedrockSettings.disabled(), serverProtocol);
    }

    private static Object newAttempt(String channelId, Channel channel, User user, ClientVersion version)
        throws Exception {
        Class<?> attemptType = Class.forName("com.hizeric.logincore.handshake.PremiumLoginListener$Attempt");
        Constructor<?> constructor = attemptType.getDeclaredConstructor(String.class, String.class, String.class,
            String.class, UUID.class, SignatureData.class, ClientVersion.class, User.class, Channel.class);
        constructor.setAccessible(true);
        return constructor.newInstance(channelId + ":1", channelId, NAME, IP, PREMIUM_UUID, null, version, user, channel);
    }

    /**
     * Attempt carrying a real ModernExchange (server key pair, salt, derived keys) so the
     * listener's modern branches can be exercised without a live client connection.
     */
    private static Object modernAttempt(EmbeddedChannel channel, User user, KeyPair serverPair, long salt,
                                        LoginFlowState phase) throws Exception {
        Object attempt = newAttempt(channel.id().asLongText(), channel, user, ClientVersion.V_26_4);
        Class<?> modernType = Class.forName("com.hizeric.logincore.handshake.PremiumLoginListener$ModernExchange");
        Constructor<?> constructor = modernType.getDeclaredConstructor(KeyPair.class, long.class);
        constructor.setAccessible(true);
        Object modern = constructor.newInstance(serverPair, salt);
        KeyPair clientPair = SessionKeyExchange.newKeyPair();
        setField(modern, "keys", clientKeys(serverPair, clientPair, salt));
        setField(attempt, "modern", modern);
        setField(attempt, "route", HandshakeProtocol.Route.MODERN);
        setField(attempt, "phase", phase);
        return attempt;
    }

    /** The client half of the exchange, used to build what a real 26.4 client would send. */
    private static SessionKeyExchange.SessionKeys clientKeys(KeyPair serverPair, KeyPair clientPair, long salt)
        throws Exception {
        byte[] shared = SessionKeyExchange.agree(clientPair.getPrivate(), serverPair.getPublic());
        return SessionKeyExchange.derive(shared, serverPair.getPublic().getEncoded(),
            clientPair.getPublic().getEncoded(), SessionKeyExchange.SERVER_ID, NAME, PROTOCOL, salt, true);
    }

    private static void invokeBeginHandshake(PremiumLoginListener listener, Object attempt) throws Exception {
        Class<?> contextType = Class.forName("com.hizeric.logincore.handshake.PremiumLoginListener$AccountContext");
        Constructor<?> contextConstructor = contextType.getDeclaredConstructor(Storage.NameSnapshot.class);
        contextConstructor.setAccessible(true);
        Object context = contextConstructor.newInstance(
            new Storage.NameSnapshot(Optional.empty(), false, Optional.empty()));
        Field lookup = contextType.getDeclaredField("lookupResult");
        lookup.setAccessible(true);
        lookup.set(context, LookupResult.premium(PREMIUM_UUID, NAME));

        Class<?> attemptType = Class.forName("com.hizeric.logincore.handshake.PremiumLoginListener$Attempt");
        Method begin = PremiumLoginListener.class.getDeclaredMethod("beginHandshake",
            attemptType, contextType, Optional.class);
        begin.setAccessible(true);
        begin.invoke(listener, attempt, context, Optional.empty());
    }

    private static void invokeCompleteSessionVerification(PremiumLoginListener listener, Object attempt,
                                                          MojangClient.SessionResult result) throws Exception {
        Class<?> attemptType = Class.forName("com.hizeric.logincore.handshake.PremiumLoginListener$Attempt");
        Method method = PremiumLoginListener.class.getDeclaredMethod("completeSessionVerification",
            attemptType, MojangClient.SessionResult.class);
        method.setAccessible(true);
        method.invoke(listener, attempt, result);
    }

    private static <T> T only(List<Object> packets, Class<T> type) {
        return packets.stream().filter(type::isInstance).map(type::cast).reduce((first, second) -> second)
            .orElseThrow(() -> new AssertionError("no " + type.getSimpleName() + " was sent"));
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

    private static ExecutorService neverRuns() {
        return new AbstractExecutorService() {
            @Override
            public void execute(Runnable command) {
                // Drop the session check: its future stays pending, isolating the pre-Mojang steps.
            }

            @Override
            public void shutdown() {
            }

            @Override
            public List<Runnable> shutdownNow() {
                return List.of();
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
    }
}
