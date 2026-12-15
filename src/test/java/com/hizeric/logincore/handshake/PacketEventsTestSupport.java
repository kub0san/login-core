package com.hizeric.logincore.handshake;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.ProtocolPacketEvent;
import com.github.retrooper.packetevents.injector.ChannelInjector;
import com.github.retrooper.packetevents.manager.player.PlayerManager;
import com.github.retrooper.packetevents.manager.protocol.ProtocolManager;
import com.github.retrooper.packetevents.manager.server.ServerManager;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.netty.NettyManager;
import com.github.retrooper.packetevents.protocol.ConnectionState;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.settings.PacketEventsSettings;
import io.github.retrooper.packetevents.impl.netty.NettyManagerImpl;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Logger;

/**
 * Minimal PacketEvents test double.
 *
 * <p>Real PacketEvents wrappers and {@link User} construction need a bootstrapped API, which a
 * plain unit test cannot provide. This support installs a fake API backed by the real Netty
 * buffer operators, builds receive events and a user with Unsafe (the same trick the other
 * seam tests use for the plugin), and records packets handed to the protocol manager. It is
 * installed per test class and removed afterwards.
 */
final class PacketEventsTestSupport {

    private PacketEventsTestSupport() {
    }

    static final class FakeApi extends PacketEventsAPI<Object> {
        private final NettyManager nettyManager = new NettyManagerImpl();
        private final PacketEventsSettings settings = new PacketEventsSettings();
        private final ServerManager serverManager = () -> ServerVersion.V_1_21_11;
        private final ProtocolManager protocolManager;
        final List<Object> sentPackets = new CopyOnWriteArrayList<>();
        final List<Object> receivedPackets = new CopyOnWriteArrayList<>();

        FakeApi() {
            InvocationHandler recording = (proxy, method, args) -> {
                switch (method.getName()) {
                    case "sendPacket", "sendPacketSilently" -> sentPackets.add(args[1]);
                    case "receivePacket", "receivePacketSilently" -> receivedPackets.add(args[1]);
                    case "toString" -> {
                        return "RecordingProtocolManager";
                    }
                    case "hashCode" -> {
                        return System.identityHashCode(proxy);
                    }
                    case "equals" -> {
                        return proxy == args[0];
                    }
                    default -> {
                    }
                }
                return defaultValue(method.getReturnType());
            };
            this.protocolManager = (ProtocolManager) Proxy.newProxyInstance(
                ProtocolManager.class.getClassLoader(), new Class<?>[]{ProtocolManager.class}, recording);
        }

        long sentCount(Class<?> wrapperType) {
            return sentPackets.stream().filter(wrapperType::isInstance).count();
        }

        long receivedCount(Class<?> wrapperType) {
            return receivedPackets.stream().filter(wrapperType::isInstance).count();
        }

        private static Object defaultValue(Class<?> type) {
            if (type == boolean.class) {
                return false;
            }
            if (type == byte.class) {
                return (byte) 0;
            }
            if (type == short.class) {
                return (short) 0;
            }
            if (type == int.class) {
                return 0;
            }
            if (type == long.class) {
                return 0L;
            }
            if (type == float.class) {
                return 0f;
            }
            if (type == double.class) {
                return 0d;
            }
            if (type == char.class) {
                return (char) 0;
            }
            return null;
        }

        @Override
        public boolean isLoaded() {
            return true;
        }

        @Override
        public void init() {
        }

        @Override
        public boolean isInitialized() {
            return true;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public Object getPlugin() {
            return null;
        }

        @Override
        public ServerManager getServerManager() {
            return serverManager;
        }

        @Override
        public ProtocolManager getProtocolManager() {
            return protocolManager;
        }

        @Override
        public PlayerManager getPlayerManager() {
            return null;
        }

        @Override
        public NettyManager getNettyManager() {
            return nettyManager;
        }

        @Override
        public ChannelInjector getInjector() {
            return null;
        }

        @Override
        public PacketEventsSettings getSettings() {
            return settings;
        }

        @Override
        public Logger getLogger() {
            return Logger.getLogger("logincore-test");
        }
    }

    static FakeApi install() {
        FakeApi api = new FakeApi();
        PacketEvents.setAPI(api);
        return api;
    }

    static void uninstall(FakeApi api) {
        if (PacketEvents.getAPI() == api) {
            PacketEvents.setAPI(null);
        }
    }

    /** A {@link User} with only the fields packet handling reads; its constructor needs a live API. */
    static User fakeUser(Object channel, ClientVersion version) throws Exception {
        User user = (User) allocate(User.class);
        setField(user, User.class, "channel", channel);
        setField(user, User.class, "clientVersion", version);
        return user;
    }

    static PacketReceiveEvent fakeEvent(Object channel, User user, PacketTypeCommon packetType, ByteBuf buffer)
        throws Exception {
        return fakeEvent(channel, user, packetType, buffer, ServerVersion.V_1_21_11);
    }

    static PacketReceiveEvent fakeEvent(Object channel, User user, PacketTypeCommon packetType, ByteBuf buffer,
                                        ServerVersion serverVersion) throws Exception {
        PacketReceiveEvent event = (PacketReceiveEvent) allocate(PacketReceiveEvent.class);
        Class<?> type = ProtocolPacketEvent.class;
        setField(event, type, "packetID", 0);
        setField(event, type, "packetType", packetType);
        setField(event, type, "serverVersion", serverVersion);
        setField(event, type, "channel", channel);
        setField(event, type, "connectionState", ConnectionState.LOGIN);
        setField(event, type, "user", user);
        setField(event, type, "byteBuf", buffer);
        setField(event, type, "cancel", false);
        return event;
    }

    /** LOGIN_START wire form for server 1.20.2+: name string, then the player UUID unconditionally. */
    static ByteBuf loginStartBuffer(String name, UUID uuid) {
        ByteBuf buffer = Unpooled.buffer();
        writeString(buffer, name);
        buffer.writeLong(uuid.getMostSignificantBits());
        buffer.writeLong(uuid.getLeastSignificantBits());
        return buffer;
    }

    static ByteBuf encryptionResponseBuffer(byte[] encryptedSharedSecret, byte[] encryptedVerifyToken) {
        ByteBuf buffer = Unpooled.buffer();
        writeByteArray(buffer, encryptedSharedSecret);
        writeByteArray(buffer, encryptedVerifyToken);
        return buffer;
    }

    /** 26.4 serverbound key: varint-prefixed X.509 client key, then the fixed 32-byte signature. */
    static ByteBuf modernKeyResponseBuffer(byte[] clientKey, byte[] signature) {
        ByteBuf buffer = Unpooled.buffer();
        writeByteArray(buffer, clientKey);
        buffer.writeBytes(signature);
        return buffer;
    }

    private static void writeString(ByteBuf buffer, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        writeByteArray(buffer, bytes);
    }

    private static void writeByteArray(ByteBuf buffer, byte[] bytes) {
        writeVarInt(buffer, bytes.length);
        buffer.writeBytes(bytes);
    }

    private static void writeVarInt(ByteBuf buffer, int value) {
        int remaining = value;
        while ((remaining & 0xFFFFFF80) != 0) {
            buffer.writeByte((remaining & 0x7F) | 0x80);
            remaining >>>= 7;
        }
        buffer.writeByte(remaining);
    }

    private static Object allocate(Class<?> type) throws Exception {
        Field field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        field.setAccessible(true);
        Object unsafe = field.get(null);
        Method allocate = unsafe.getClass().getMethod("allocateInstance", Class.class);
        return allocate.invoke(unsafe, type);
    }

    private static void setField(Object target, Class<?> type, String name, Object value) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
