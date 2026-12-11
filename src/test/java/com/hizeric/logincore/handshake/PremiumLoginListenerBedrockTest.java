package com.hizeric.logincore.handshake;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.wrapper.login.server.WrapperLoginServerDisconnect;
import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.bedrock.BedrockSettings;
import com.hizeric.logincore.bedrock.BedrockSupport;
import com.hizeric.logincore.session.VerifiedSessions;
import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** B3 forgery matrix: the bypass needs enabled + trusted address + exact Floodgate UUID/name pair. */
class PremiumLoginListenerBedrockTest {

    private static final UUID BEDROCK_UUID = UUID.fromString("00000000-0000-0000-0009-0123456789ab");
    private static final String CORRECT_NAME = ".Steve";
    private static final String TRUSTED_IP = "127.0.0.1";
    private static final String UNTRUSTED_IP = "203.0.113.9";

    private static PacketEventsTestSupport.FakeApi fakeApi;

    /** Fake Floodgate seam: only BEDROCK_UUID + ".Steve" is a real Floodgate login. */
    private static final BedrockSupport FAKE = new BedrockSupport() {
        @Override
        public boolean isBedrock(UUID uuid) {
            return BEDROCK_UUID.equals(uuid);
        }

        @Override
        public boolean matchesLogin(UUID uuid, String loginName) {
            return BEDROCK_UUID.equals(uuid) && CORRECT_NAME.equals(loginName);
        }

        @Override
        public boolean sendAuthForm(Player player, boolean registered,
                                    Consumer<Submission> onSubmit, Runnable onClosed) {
            return false;
        }

        @Override
        public boolean available() {
            return true;
        }
    };

    private static BedrockSettings enabledSettings() {
        return BedrockSettings.from(true, "PASSWORD", true, List.of(TRUSTED_IP), true, 5, null);
    }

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
    void correctPairFromTrustedAddressIsAccepted() {
        assertTrue(PremiumLoginListener.bedrockLoginAccepted(FAKE, enabledSettings(),
            BEDROCK_UUID, CORRECT_NAME, TRUSTED_IP));
    }

    @Test
    void correctPairFromUntrustedAddressIsRejected() {
        assertFalse(PremiumLoginListener.bedrockLoginAccepted(FAKE, enabledSettings(),
            BEDROCK_UUID, CORRECT_NAME, UNTRUSTED_IP));
    }

    @Test
    void forgedUuidWithPremiumNameIsRejected() {
        // An attacker replaying the Bedrock UUID with a premium Java name must not bypass.
        assertFalse(PremiumLoginListener.bedrockLoginAccepted(FAKE, enabledSettings(),
            BEDROCK_UUID, "Notch", TRUSTED_IP));
        assertFalse(PremiumLoginListener.bedrockLoginAccepted(FAKE, enabledSettings(),
            UUID.randomUUID(), "Notch", TRUSTED_IP));
    }

    @Test
    void javaClientWithDottedNameIsRejected() {
        // A dotted/prefixed name alone proves nothing without the exact Floodgate pair.
        assertFalse(PremiumLoginListener.bedrockLoginAccepted(FAKE, enabledSettings(),
            UUID.randomUUID(), CORRECT_NAME, TRUSTED_IP));
    }

    @Test
    void disabledBedrockNeverAccepts() {
        assertFalse(PremiumLoginListener.bedrockLoginAccepted(FAKE, BedrockSettings.disabled(),
            BEDROCK_UUID, CORRECT_NAME, TRUSTED_IP));
        assertFalse(PremiumLoginListener.bedrockLoginAccepted(BedrockSupport.DISABLED, enabledSettings(),
            BEDROCK_UUID, CORRECT_NAME, TRUSTED_IP));
    }

    @Test
    void trustedBedrockLoginStartPassesThroughUncancelled() throws Exception {
        PremiumLoginListener listener = listener(enabledSettings(), TRUSTED_IP);
        EmbeddedChannel channel = new EmbeddedChannel();
        User user = PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_1_21_11);
        ByteBuf buffer = PacketEventsTestSupport.loginStartBuffer(CORRECT_NAME, BEDROCK_UUID);
        PacketReceiveEvent event = PacketEventsTestSupport.fakeEvent(
            channel, user, PacketType.Login.Client.LOGIN_START, buffer);
        try {
            listener.onPacketReceive(event);
            assertFalse(event.isCancelled(), "accepted Bedrock login must reach Floodgate uncancelled");
            assertEquals(0, fakeApi.sentCount(WrapperLoginServerDisconnect.class));
            assertTrue(attempts(listener).isEmpty(), "no Java attempt may be created for Bedrock");
        } finally {
            buffer.release();
        }
    }

    @Test
    void untrustedBedrockLoginStartIsCancelledAndDisconnected() throws Exception {
        PremiumLoginListener listener = listener(enabledSettings(), UNTRUSTED_IP);
        EmbeddedChannel channel = new EmbeddedChannel();
        User user = PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_1_21_11);
        ByteBuf buffer = PacketEventsTestSupport.loginStartBuffer(CORRECT_NAME, BEDROCK_UUID);
        PacketReceiveEvent event = PacketEventsTestSupport.fakeEvent(
            channel, user, PacketType.Login.Client.LOGIN_START, buffer);
        try {
            listener.onPacketReceive(event);
            assertTrue(event.isCancelled());
            assertEquals(1, fakeApi.sentCount(WrapperLoginServerDisconnect.class));
            assertTrue(attempts(listener).isEmpty());
        } finally {
            buffer.release();
        }
    }

    @Test
    void disabledBedrockLoginStartKeepsOldInvalidNameBehaviour() throws Exception {
        PremiumLoginListener listener = listener(BedrockSettings.disabled(), TRUSTED_IP);
        EmbeddedChannel channel = new EmbeddedChannel();
        User user = PacketEventsTestSupport.fakeUser(channel, ClientVersion.V_1_21_11);
        ByteBuf buffer = PacketEventsTestSupport.loginStartBuffer(CORRECT_NAME, BEDROCK_UUID);
        PacketReceiveEvent event = PacketEventsTestSupport.fakeEvent(
            channel, user, PacketType.Login.Client.LOGIN_START, buffer);
        try {
            listener.onPacketReceive(event);
            assertTrue(event.isCancelled());
            assertEquals(1, fakeApi.sentCount(WrapperLoginServerDisconnect.class));
        } finally {
            buffer.release();
        }
    }

    private PremiumLoginListener listener(BedrockSettings settings, String remoteIp) {
        PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), null,
            new VerifiedSessions(), null, null, null, new LoginMetrics(), FAKE, settings);
        listener.remoteIpResolver = event -> remoteIp;
        return listener;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> attempts(PremiumLoginListener listener) throws Exception {
        Field field = PremiumLoginListener.class.getDeclaredField("attempts");
        field.setAccessible(true);
        return (Map<String, Object>) field.get(listener);
    }
}
