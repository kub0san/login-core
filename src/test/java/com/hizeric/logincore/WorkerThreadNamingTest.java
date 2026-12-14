package com.hizeric.logincore;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ThreadFactory;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkerThreadNamingTest {

    private static final Logger LOGGER = Logger.getLogger("worker-naming-test");

    @Test
    void namesAreOneBasedMonotonicUniqueAndMatchPattern() {
        ThreadFactory factory = LoginCore.workerThreadFactory(LOGGER);
        Set<String> names = new HashSet<>();
        for (int i = 1; i <= 50; i++) {
            Thread thread = factory.newThread(() -> { });
            assertEquals("login-core-worker-" + i, thread.getName());
            assertTrue(thread.getName().matches("login-core-worker-\\d+"));
            assertTrue(names.add(thread.getName()), "worker names must never be reused");
            assertTrue(thread.isDaemon());
            assertEquals(Thread.NORM_PRIORITY, thread.getPriority());
        }
    }

    @Test
    void poolIsSizedSoEveryConfiguredThreadCanRunConcurrently() {
        java.util.concurrent.ThreadPoolExecutor pool = LoginCore.newWorkerPool(LOGGER);
        try {
            // With a bounded queue, ThreadPoolExecutor only grows past the core size when the
            // queue is full, so core must equal the intended concurrency (4).
            assertEquals(4, pool.getCorePoolSize());
            assertEquals(4, pool.getMaximumPoolSize());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void uncaughtExceptionIsLoggedByPluginLogger() {
        Logger logger = Logger.getLogger("worker-uncaught-test");
        Level previousLevel = logger.getLevel();
        boolean previousParentHandlers = logger.getUseParentHandlers();
        logger.setLevel(Level.FINE);
        logger.setUseParentHandlers(false);
        LogRecord[] captured = new LogRecord[1];
        Handler recorder = new Handler() {
            @Override
            public void publish(LogRecord record) {
                captured[0] = record;
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(recorder);
        try {
            Thread thread = LoginCore.workerThreadFactory(logger).newThread(() -> { });
            RuntimeException failure = new RuntimeException("boom");
            thread.getUncaughtExceptionHandler().uncaughtException(thread, failure);

            assertEquals(Level.SEVERE, captured[0].getLevel());
            assertTrue(captured[0].getMessage().contains(thread.getName()));
            assertSame(failure, captured[0].getThrown());
        } finally {
            logger.removeHandler(recorder);
            logger.setLevel(previousLevel);
            logger.setUseParentHandlers(previousParentHandlers);
        }
    }
}
