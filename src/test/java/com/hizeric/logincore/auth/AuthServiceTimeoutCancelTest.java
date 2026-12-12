package com.hizeric.logincore.auth;

import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.TestUuids;
import com.hizeric.logincore.mojang.LookupResult;
import com.hizeric.logincore.mojang.RateBudget;
import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.storage.Storage;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuthServiceTimeoutCancelTest {

    @TempDir
    Path temporaryDirectory;

    /**
     * A registration whose SQL insert is still queued when the AuthService wait times out
     * must not write its account/classification rows after the SQL thread unblocks: the user
     * was already told the server is busy (#12 timeout prong, round 1).
     */
    @Test
    void timedOutRegistrationWritesNoRowAfterSqlThreadUnblocks() throws Exception {
        Path database = temporaryDirectory.resolve("timeout-cancel.db");
        CountDownLatch hashStarted = new CountDownLatch(1);
        CountDownLatch hashRelease = new CountDownLatch(1);
        ExecutorService hashBacking = Executors.newSingleThreadExecutor();
        Executor gatedWorkers = task -> hashBacking.execute(() -> {
            hashStarted.countDown();
            try {
                hashRelease.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
            task.run();
        });
        Storage storage = new Storage(database, Duration.ofDays(7), gatedWorkers);
        AuthState state = new AuthState();
        List<String> messages = new CopyOnWriteArrayList<>();
        AuthService service = new AuthService(TestPlugin.create(), Runnable::run, storage, state,
            "ENFORCE", (name, ip) -> LookupResult.notPremium(),
            new RateBudget(1_000_000, Duration.ofMinutes(10), 1_000_000, Duration.ofMinutes(10)),
            Runnable::run, true);
        service.storageTimeoutSeconds = 1;

        CountDownLatch sqlStarted = new CountDownLatch(1);
        CountDownLatch sqlRelease = new CountDownLatch(1);
        ExecutorService registerThread = Executors.newSingleThreadExecutor();
        try {
            Player player = player("TimeoutGuy", messages);
            registerThread.execute(() -> service.submitRegister(player, "secret12", "secret12"));
            // Classification read has finished and BCrypt is gated: the insert does not exist yet.
            assertTrue(hashStarted.await(10, TimeUnit.SECONDS), "BCrypt stage should have started");

            // Occupy the single SQL thread so the insert stays queued once BCrypt completes.
            storage.run(connection -> {
                sqlStarted.countDown();
                try {
                    sqlRelease.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new java.sql.SQLException("blocked SQL work interrupted", ex);
                }
                return null;
            });
            assertTrue(sqlStarted.await(10, TimeUnit.SECONDS), "blocking SQL work should be running");

            hashRelease.countDown();
            // The insert is queued behind the blocker; the 1s AuthService wait times out and
            // the user is told the server is busy.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline
                    && messages.stream().noneMatch(message -> message.contains("busy"))) {
                Thread.sleep(25);
            }
            assertTrue(messages.stream().anyMatch(message -> message.contains("busy")),
                "timed-out registration must reply SERVER_BUSY, got: " + messages);

            sqlRelease.countDown();
            // FIFO barrier: anything enqueued ahead of this has executed by now.
            storage.summary().get(10, TimeUnit.SECONDS);

            assertFalse(storage.isRegistered("TimeoutGuy").get(),
                "timed-out registration must write no account row");
            assertTrue(storage.classification("TimeoutGuy").get().isEmpty(),
                "timed-out registration must write no classification row");
            assertFalse(state.isAuthenticated(TestUuids.of("TimeoutGuy")));
        } finally {
            hashRelease.countDown();
            sqlRelease.countDown();
            registerThread.shutdownNow();
            hashBacking.shutdownNow();
            storage.close();
        }
    }

    private static Player player(String name, List<String> messages) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
            (self, method, args) -> switch (method.getName()) {
                case "getName" -> name;
                case "getUniqueId" -> TestUuids.of(name);
                case "getAddress" -> null;
                case "isOnline" -> true;
                case "sendMessage" -> {
                    if (args[args.length - 1] instanceof Component component) {
                        messages.add(PlainTextComponentSerializer.plainText().serialize(component));
                    }
                    yield null;
                }
                case "equals" -> self == args[0];
                case "hashCode" -> System.identityHashCode(self);
                case "toString" -> "Player[" + name + "]";
                default -> defaultValue(method.getReturnType());
            });
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == char.class) return '\0';
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        return null;
    }
}
