package com.hizeric.logincore;

import com.hizeric.logincore.command.LoginCommand;
import com.hizeric.logincore.mojang.RateBudget;
import com.hizeric.logincore.session.AuthState;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RejectedExecutionPolicyTest {

    @Test
    void saturatedPoolRunsOverflowOnTheSubmittingThread() throws Exception {
        ThreadPoolExecutor pool = LoginCore.newWorkerPool(Logger.getLogger("rejection-policy-test"));
        int core = pool.getCorePoolSize();
        int max = pool.getMaximumPoolSize();
        int queue = pool.getQueue().remainingCapacity();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(max);
        Runnable blocker = () -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        };
        try {
            for (int i = 0; i < core; i++) {
                pool.execute(blocker);
            }
            for (int i = 0; i < queue; i++) {
                pool.execute(blocker);
            }
            for (int i = 0; i < max - core; i++) {
                pool.execute(blocker);
            }
            assertTrue(started.await(5, TimeUnit.SECONDS), "all workers should be occupied");
            AtomicReference<String> callerThread = new AtomicReference<>();
            pool.execute(() -> callerThread.set(Thread.currentThread().getName()));
            assertEquals(Thread.currentThread().getName(), callerThread.get(),
                "CallerRunsPolicy must backpressure the submitter instead of dropping work");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void shutdownSilentlyDiscardsTasksAndFactoryStillNamesThreads() {
        ThreadPoolExecutor pool = LoginCore.newWorkerPool(Logger.getLogger("rejection-shutdown-test"));
        pool.shutdownNow();
        AtomicBoolean ran = new AtomicBoolean();
        pool.execute(() -> ran.set(true));
        assertFalse(ran.get(), "CallerRunsPolicy silently discards work once the executor is shut down");
        Thread thread = pool.getThreadFactory().newThread(() -> { });
        assertTrue(thread.getName().matches("login-core-worker-\\d+"));
    }

    @Test
    void commandReportsServerBusyWhenExecutorRejects() {
        Executor rejecting = task -> {
            throw new RejectedExecutionException("shut down");
        };
        LoginCommand command = new LoginCommand(TestPlugin.create(), rejecting, null, new AuthState(),
            player -> true, new RateBudget(1_000, Duration.ofMinutes(10), 100, Duration.ofMinutes(1)));
        List<String> messages = new ArrayList<>();

        assertTrue(command.onCommand(player(messages), null, "login", new String[]{"secret12"}));

        assertTrue(messages.stream().anyMatch(message -> message.contains("busy")), messages.toString());
    }

    private static Player player(List<String> messages) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
            (self, method, args) -> switch (method.getName()) {
                case "getName" -> "SomeGuy";
                case "getAddress" -> null;
                case "isOnline" -> true;
                case "sendMessage" -> {
                    if (args != null && args.length > 0 && args[args.length - 1] instanceof Component component) {
                        messages.add(PlainTextComponentSerializer.plainText().serialize(component));
                    } else if (args != null && args.length > 0 && args[args.length - 1] instanceof String text) {
                        messages.add(text);
                    }
                    yield null;
                }
                case "equals" -> self == args[0];
                case "hashCode" -> System.identityHashCode(self);
                default -> null;
            });
    }
}
