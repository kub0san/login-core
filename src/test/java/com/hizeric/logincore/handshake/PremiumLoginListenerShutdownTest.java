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
import io.netty.channel.ChannelFuture;
import io.netty.channel.DefaultChannelId;
import io.netty.channel.EventLoop;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.GenericFutureListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** shutdown() must not mutate attempts off-thread when the channel event loop rejects work. */
class PremiumLoginListenerShutdownTest {

    private static final String IP = "10.8.0.1";
    private static final String NAME = "ShutdownGuy";
    private static final UUID UUID_HINT = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1");

    @TempDir
    Path temporaryDirectory;

    @Test
    void rejectingEventLoopClosesChannelAndDefersCleanupToCloseFuture() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("shutdown-reject.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            LoginMetrics metrics = new LoginMetrics();
            PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), storage,
                sessions, null, null, null, metrics);
            FakeChannel fake = new FakeChannel(false, new RejectedExecutionException("event loop stopped"));
            Object attempt = newAttempt("reject:1", "reject-channel", fake.channel);
            setField(attempt, "nameReserved", true);
            setField(attempt, "ipCounted", true);
            CompletableFuture<String> storageFuture = new CompletableFuture<>();
            setField(attempt, "storageFuture", storageFuture);
            attempts(listener).put("reject-channel", attempt);
            sessions.put(session("reject:1"));
            throttle(listener).reserve(IP, NAME.toLowerCase(java.util.Locale.ROOT), 2);
            // Production wiring: handleLoginStart registers release(connectionId, true) on closeFuture.
            fake.closeFuture.addListener(ignored -> fireRelease(listener, "reject:1"));

            listener.shutdown();

            assertTrue(fake.closed.get(), "a rejecting event loop must still close the channel");
            assertTrue(attempts(listener).containsKey("reject-channel"),
                "shutdown must not remove the attempt inline on the caller thread");
            assertEquals(1, sessions.size(), "verified sessions must not be mutated inline");
            assertEquals(1, throttle(listener).count(IP), "the throttle reservation must not be released inline");
            assertFalse(storageFuture.isCancelled(), "inline cleanup must not cancel the storage future");
            assertEquals(0, metrics.snapshot().failed());

            // The event loop eventually fires closeFuture; that listener performs the cleanup.
            fake.fireCloseFuture();

            assertTrue(attempts(listener).isEmpty(), "closeFuture must release the attempt");
            assertEquals(0, sessions.size());
            assertEquals(0, throttle(listener).count(IP));
            assertEquals(LoginFlowState.CLOSED, field(attempt, "phase"));
            assertTrue(storageFuture.isCancelled());
        }
    }

    @Test
    void oneFailingEventLoopDoesNotAbortOtherCleanups() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("shutdown-continue.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), storage,
                sessions, null, null, null, new LoginMetrics());
            FakeChannel broken = new FakeChannel(false, new IllegalStateException("unexpected failure"));
            FakeChannel closing = new FakeChannel(false, new RejectedExecutionException("stopped"));
            Object first = newAttempt("broken:1", "broken-channel", broken.channel);
            Object second = newAttempt("closing:1", "closing-channel", closing.channel);
            attempts(listener).put("broken-channel", first);
            attempts(listener).put("closing-channel", second);
            sessions.put(session("broken:1"));
            sessions.put(session("closing:1"));
            closing.closeFuture.addListener(ignored -> fireRelease(listener, "closing:1"));

            listener.shutdown();

            assertFalse(broken.closed.get(), "an unexpected failure must be logged, not closed inline");
            assertTrue(closing.closed.get(), "later attempts must still be processed");
            assertTrue(attempts(listener).containsKey("broken-channel"));
            assertTrue(attempts(listener).containsKey("closing-channel"),
                "cleanup stays pending until closeFuture fires");

            closing.fireCloseFuture();
            assertTrue(attempts(listener).containsKey("broken-channel"));
            assertFalse(attempts(listener).containsKey("closing-channel"));
            assertEquals(1, sessions.size());
        }
    }

    @Test
    void cleanupRunsOnTheChannelEventLoopWhenAvailable() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("shutdown-inloop.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            PremiumLoginListener listener = new PremiumLoginListener(TestPlugin.create(), storage,
                sessions, null, null, null, new LoginMetrics());
            FakeChannel fake = new FakeChannel(true, null);
            Object attempt = newAttempt("inloop:1", "inloop-channel", fake.channel);
            setField(attempt, "nameReserved", true);
            attempts(listener).put("inloop-channel", attempt);
            sessions.put(session("inloop:1"));

            listener.shutdown();

            assertTrue(fake.closed.get(), "the scheduled cleanup closes the channel");
            assertTrue(attempts(listener).isEmpty());
            assertEquals(0, sessions.size());
            assertEquals(LoginFlowState.CLOSED, field(attempt, "phase"));
        }
    }

    private static VerifiedSession session(String connectionId) {
        return new VerifiedSession(connectionId, NAME, IP,
            MojangClient.SessionResult.verified(UUID_HINT, NAME),
            Optional.empty(), false, false, false, true, "AUTO");
    }

    private static Object newAttempt(String connectionId, String channelId, Channel channel) throws Exception {
        Class<?> attemptType = Class.forName("com.hizeric.logincore.handshake.PremiumLoginListener$Attempt");
        Constructor<?> constructor = attemptType.getDeclaredConstructor(String.class, String.class, String.class,
            String.class, UUID.class, SignatureData.class, ClientVersion.class, User.class, Channel.class);
        constructor.setAccessible(true);
        return constructor.newInstance(connectionId, channelId, NAME, IP, UUID_HINT, null,
            ClientVersion.UNKNOWN, null, channel);
    }

    private static void invokeRelease(PremiumLoginListener listener, String connectionId, boolean removeVerified)
        throws Exception {
        Method release = PremiumLoginListener.class.getDeclaredMethod("release", String.class, boolean.class);
        release.setAccessible(true);
        release.invoke(listener, connectionId, removeVerified);
    }

    /** GenericFutureListener cannot declare checked exceptions; wrap the reflective call. */
    private static void fireRelease(PremiumLoginListener listener, String connectionId) {
        try {
            invokeRelease(listener, connectionId, true);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> attempts(PremiumLoginListener listener) throws Exception {
        Field field = PremiumLoginListener.class.getDeclaredField("attempts");
        field.setAccessible(true);
        return (Map<String, Object>) field.get(listener);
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

    /** Minimal Netty stand-in so RejectedExecutionException can be forced without a mocking library. */
    private static final class FakeChannel {
        final AtomicBoolean closed = new AtomicBoolean();
        final EventLoop eventLoop;
        final ChannelFuture closeFuture;
        // Non-final: the closeFuture proxy reads this field before the channel proxy is created.
        Channel channel = null;
        private final List<GenericFutureListener<? extends Future<? super Void>>> listeners = new ArrayList<>();

        FakeChannel(boolean inEventLoop, RuntimeException executeFailure) {
            ClassLoader loader = Channel.class.getClassLoader();
            eventLoop = (EventLoop) Proxy.newProxyInstance(loader, new Class<?>[]{EventLoop.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "inEventLoop":
                            return inEventLoop;
                        case "execute":
                            if (executeFailure != null) {
                                throw executeFailure;
                            }
                            return null;
                        case "toString":
                            return "fake-event-loop";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });
            closeFuture = (ChannelFuture) Proxy.newProxyInstance(loader, new Class<?>[]{ChannelFuture.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "addListener":
                            listeners.add(asListener(args[0]));
                            return proxy;
                        case "addListeners":
                            if (args != null) {
                                for (Object arg : args) {
                                    listeners.add(asListener(arg));
                                }
                            }
                            return proxy;
                        case "isDone":
                        case "isSuccess":
                            return true;
                        case "channel":
                            return channel;
                        case "cause":
                            return null;
                        case "sync":
                        case "syncUninterruptibly":
                        case "await":
                        case "awaitUninterruptibly":
                            return proxy;
                        case "toString":
                            return "fake-close-future";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });
            channel = (Channel) Proxy.newProxyInstance(loader, new Class<?>[]{Channel.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "eventLoop":
                            return eventLoop;
                        case "closeFuture":
                            return closeFuture;
                        case "id":
                            return DefaultChannelId.newInstance();
                        case "isActive":
                            return !closed.get();
                        case "close":
                            closed.set(true);
                            return closeFuture;
                        case "toString":
                            return "fake-channel";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });
        }

        void fireCloseFuture() throws Exception {
            for (GenericFutureListener<? extends Future<? super Void>> listener : listeners) {
                @SuppressWarnings("unchecked")
                GenericFutureListener<Future<? super Void>> typed =
                    (GenericFutureListener<Future<? super Void>>) listener;
                typed.operationComplete(closeFuture);
            }
        }

        @SuppressWarnings("unchecked")
        private static GenericFutureListener<? extends Future<? super Void>> asListener(Object value) {
            return (GenericFutureListener<? extends Future<? super Void>>) value;
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == char.class) {
            return (char) 0;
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
        return null;
    }
}
