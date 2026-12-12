package com.hizeric.logincore.command;

import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.TestUuids;
import com.hizeric.logincore.command.PasswordCommandTestSupport.MutablePlayer;
import com.hizeric.logincore.command.PasswordCommandTestSupport.Recorder;
import com.hizeric.logincore.mojang.RateBudget;
import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.storage.Storage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChangepasswordCommandTest {

    @TempDir
    Path temporaryDirectory;

    private Storage storage;
    private AuthState state;
    private ChangepasswordCommand command;

    @BeforeEach
    void setUp() throws Exception {
        storage = new Storage(temporaryDirectory.resolve("changepassword.db"));
        storage.registerPlayer("OfflineGuy", "secret12").get();
        state = new AuthState();
        command = new ChangepasswordCommand(TestPlugin.create(), Runnable::run, storage, state,
            PasswordCommandTestSupport.permissiveBudget());
    }

    @AfterEach
    void tearDown() {
        storage.close();
    }

    @Test
    void changesPasswordAfterVerifyingTheOldOne() throws Exception {
        state.authenticate(TestUuids.of("OfflineGuy"));
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy");

        assertTrue(command.onCommand(player.player(), null, "changepassword",
            new String[]{"secret12", "newsecret"}));

        assertFalse(storage.verifyPassword("OfflineGuy", "secret12").get());
        assertTrue(storage.verifyPassword("OFFLINEGUY", "newsecret").get());
        assertTrue(storage.authmeToken("OfflineGuy").get().isEmpty(),
            "a password change clears the stable account token");
        assertTrue(player.said("password changed"), player.transcript());
    }

    @Test
    void wrongOldPasswordLeavesThePasswordAlone() throws Exception {
        state.authenticate(TestUuids.of("OfflineGuy"));
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy");

        assertTrue(command.onCommand(player.player(), null, "changepassword",
            new String[]{"wrongold", "newsecret"}));

        assertTrue(storage.verifyPassword("OfflineGuy", "secret12").get());
        assertFalse(storage.verifyPassword("OfflineGuy", "newsecret").get());
        assertTrue(player.said("incorrect"), player.transcript());
    }

    @Test
    void unauthenticatedPlayerCannotProbePasswords() throws Exception {
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy");

        assertTrue(command.onCommand(player.player(), null, "changepassword",
            new String[]{"secret12", "newsecret"}));

        assertTrue(storage.verifyPassword("OfflineGuy", "secret12").get(),
            "a pre-auth command must not consume or change the stored password");
        assertFalse(storage.verifyPassword("OfflineGuy", "newsecret").get());
        assertFalse(player.said("incorrect"), player.transcript());
        assertTrue(player.said("Log in first"), player.transcript());
    }

    @Test
    void shortNewPasswordIsRejected() throws Exception {
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy");

        assertTrue(command.onCommand(player.player(), null, "changepassword",
            new String[]{"secret12", "short"}));

        assertTrue(storage.verifyPassword("OfflineGuy", "secret12").get());
        assertTrue(player.said("6 and 72 bytes"), player.transcript());
    }

    @Test
    void premiumClassificationRejectsPasswordChange() throws Exception {
        storage.setClassification("PremiumGuy", "PREMIUM").get();
        storage.registerPlayer("PremiumGuy", "secret12").get();
        state.authenticate(TestUuids.of("PremiumGuy"));
        Recorder player = PasswordCommandTestSupport.player("PremiumGuy");

        assertTrue(command.onCommand(player.player(), null, "changepassword",
            new String[]{"secret12", "newsecret"}));

        assertTrue(storage.verifyPassword("PremiumGuy", "secret12").get());
        assertTrue(player.transcript().toLowerCase().contains("premium accounts"), player.transcript());
    }

    @Test
    void lowercasePremiumClassificationRejectsPasswordChange() throws Exception {
        storage.registerPlayer("PremiumGuy", "secret12").get();
        PasswordCommandTestSupport.storeRawClassification(
            temporaryDirectory.resolve("changepassword.db"), "PremiumGuy", "premium");
        assertEquals("premium", storage.classification("PremiumGuy").get().orElseThrow());
        state.authenticate(TestUuids.of("PremiumGuy"));
        Recorder player = PasswordCommandTestSupport.player("PremiumGuy");

        assertTrue(command.onCommand(player.player(), null, "changepassword",
            new String[]{"secret12", "newsecret"}));

        assertTrue(storage.verifyPassword("PremiumGuy", "secret12").get());
        assertFalse(storage.verifyPassword("PremiumGuy", "newsecret").get());
        assertTrue(player.transcript().toLowerCase().contains("premium accounts"), player.transcript());
    }

    @Test
    void controlCharactersInPasswordsAreRejectedBeforeWork() throws Exception {
        state.authenticate(TestUuids.of("OfflineGuy"));
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy");

        assertTrue(command.onCommand(player.player(), null, "changepassword",
            new String[]{"secret12", "newsecret\n"}));

        assertTrue(player.said("Invalid password"), player.transcript());
        assertTrue(storage.verifyPassword("OfflineGuy", "secret12").get());
    }

    @Test
    void concurrentSecondChangeIsRefusedBusyBeforeVerifyAndFirstCompletes() throws Exception {
        // #37: mirror /claim's guard — a second submit while the first change is queued
        // must be refused busy before reaching storage BCrypt verify/write.
        AtomicInteger bcryptTasks = new AtomicInteger();
        Executor countingWorkers = task -> {
            bcryptTasks.incrementAndGet();
            task.run();
        };
        try (Storage countingStorage = new Storage(
                temporaryDirectory.resolve("changepassword-concurrent.db"), Duration.ofDays(7), countingWorkers)) {
            countingStorage.registerPlayer("OfflineGuy", "secret12").get();
            bcryptTasks.set(0);
            java.util.List<Runnable> queued = new CopyOnWriteArrayList<>();
            Executor queueingWorkers = queued::add;
            ChangepasswordCommand queuedCommand = new ChangepasswordCommand(TestPlugin.create(),
                queueingWorkers, countingStorage, state, PasswordCommandTestSupport.permissiveBudget());
            state.authenticate(TestUuids.of("OfflineGuy"));
            Recorder player = PasswordCommandTestSupport.player("OfflineGuy", "203.0.113.1");

            assertTrue(queuedCommand.onCommand(player.player(), null, "changepassword",
                new String[]{"secret12", "newsecret"}));
            assertEquals(1, queued.size(), "the first change must be queued exactly once");

            assertTrue(queuedCommand.onCommand(player.player(), null, "changepassword",
                new String[]{"secret12", "secondsecret"}));
            assertEquals(1, queued.size(), "the concurrent second change must not queue a second worker path");
            assertEquals(0, bcryptTasks.get(),
                "the busy refusal must happen before any BCrypt verify/write is submitted");
            assertTrue(player.said("already in progress"), player.transcript());

            queued.get(0).run();
            assertTrue(countingStorage.verifyPassword("OFFLINEGUY", "newsecret").get(),
                "the first change completes with its own new password");
            assertFalse(countingStorage.verifyPassword("OfflineGuy", "secondsecret").get(),
                "the refused second change must never land");
            assertTrue(player.said("password changed"), player.transcript());
        }
    }

    @Test
    void passwordChangeUsesNameSnapshotCapturedAtSubmit() throws Exception {
        // #37: the worker must not re-read the live Player name after submit.
        java.util.List<Runnable> queued = new CopyOnWriteArrayList<>();
        Executor queueingWorkers = queued::add;
        ChangepasswordCommand queuedCommand = new ChangepasswordCommand(TestPlugin.create(),
            queueingWorkers, storage, state, PasswordCommandTestSupport.permissiveBudget());
        state.authenticate(TestUuids.of("OfflineGuy"));
        MutablePlayer player = PasswordCommandTestSupport.mutablePlayer("OfflineGuy", "203.0.113.1");

        assertTrue(queuedCommand.onCommand(player.recorder().player(), null, "changepassword",
            new String[]{"secret12", "newsecret"}));
        player.name().set("MutatedGuy");
        queued.get(0).run();

        assertTrue(storage.verifyPassword("OfflineGuy", "newsecret").get(),
            "the change must apply to the submit-time name snapshot");
        assertFalse(storage.verifyPassword("MutatedGuy", "newsecret").get());
        assertTrue(player.recorder().said("password changed"), player.recorder().transcript());
    }

    @Test
    void tabCompletionNeverSuggestsPasswords() {
        assertTrue(command.onTabComplete(PasswordCommandTestSupport.player("OfflineGuy").player(), null,
            "changepassword", new String[]{""}).isEmpty());
    }

    @Test
    void fiveWrongOldPasswordsKickAndLeaveThePasswordAlone() throws Exception {
        state.authenticate(TestUuids.of("OfflineGuy"));
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy", "203.0.113.1");

        for (int attempt = 1; attempt <= 5; attempt++) {
            assertTrue(command.onCommand(player.player(), null, "changepassword",
                new String[]{"wrongold", "newsecret"}));
            assertEquals(attempt < 5 ? 0 : 1, player.kicks().size(), player.transcript());
        }

        assertTrue(player.kicks().get(0).contains("Too many failed password-change attempts"),
            player.kicks().toString());
        assertTrue(storage.verifyPassword("OfflineGuy", "secret12").get());
        assertFalse(storage.verifyPassword("OfflineGuy", "newsecret").get());
    }

    @Test
    void sixthAttemptFromFreshIpIsRefusedEvenWithTheCorrectPassword() throws Exception {
        state.authenticate(TestUuids.of("OfflineGuy"));
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy", "203.0.113.1");

        for (int attempt = 1; attempt <= 5; attempt++) {
            command.onCommand(player.player(), null, "changepassword",
                new String[]{"wrongold", "newsecret"});
        }
        assertEquals(1, player.kicks().size(), player.transcript());

        Recorder freshIp = PasswordCommandTestSupport.player("OfflineGuy", "198.51.100.7");
        assertTrue(command.onCommand(freshIp.player(), null, "changepassword",
            new String[]{"secret12", "newsecret"}));

        assertEquals(1, freshIp.kicks().size(), freshIp.transcript());
        assertTrue(freshIp.kicks().get(0).contains("Too many failed password-change attempts"),
            freshIp.kicks().toString());
        assertTrue(storage.verifyPassword("OfflineGuy", "secret12").get(),
            "the locked-out attempt must not change the password");
        assertFalse(storage.verifyPassword("OfflineGuy", "newsecret").get());
    }

    @Test
    void successfulChangeResetsTheNameCounter() throws Exception {
        state.authenticate(TestUuids.of("OfflineGuy"));
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy", "203.0.113.1");

        for (int attempt = 0; attempt < 4; attempt++) {
            command.onCommand(player.player(), null, "changepassword",
                new String[]{"wrongold", "newsecret"});
        }
        assertTrue(command.onCommand(player.player(), null, "changepassword",
            new String[]{"secret12", "newsecret"}));
        assertTrue(player.said("password changed"), player.transcript());

        // Fresh IP isolates the per-name counter (the per-IP counter is deliberately kept).
        Recorder freshIp = PasswordCommandTestSupport.player("OfflineGuy", "198.51.100.9");
        assertTrue(command.onCommand(freshIp.player(), null, "changepassword",
            new String[]{"wrongold", "anothersecret"}));
        assertTrue(freshIp.said("incorrect"), freshIp.transcript());
        assertTrue(freshIp.kicks().isEmpty(), freshIp.kicks().toString());
    }

    @Test
    void wrongOldPasswordsFromDifferentNamesShareTheIpBudget() throws Exception {
        storage.registerPlayer("SecondGuy", "secret12").get();
        state.authenticate(TestUuids.of("OfflineGuy"));
        state.authenticate(TestUuids.of("SecondGuy"));
        Recorder first = PasswordCommandTestSupport.player("OfflineGuy", "203.0.113.1");
        Recorder second = PasswordCommandTestSupport.player("SecondGuy", "203.0.113.1");

        for (int attempt = 0; attempt < 2; attempt++) {
            command.onCommand(first.player(), null, "changepassword", new String[]{"wrongold", "newsecret"});
        }
        for (int attempt = 1; attempt <= 3; attempt++) {
            command.onCommand(second.player(), null, "changepassword", new String[]{"wrongold", "newsecret"});
            assertEquals(attempt < 3 ? 0 : 1, second.kicks().size(), second.transcript());
        }

        assertTrue(first.kicks().isEmpty(), first.kicks().toString());
        assertEquals(1, second.kicks().size());
    }

    @Test
    void perIpBudgetBlocksRotatedNames() {
        RateBudget budget = new RateBudget(100, Duration.ofMinutes(10), 1, Duration.ofMinutes(1));
        ChangepasswordCommand limited =
            new ChangepasswordCommand(TestPlugin.create(), Runnable::run, storage, state, budget);
        state.authenticate(TestUuids.of("OfflineGuy"));
        state.authenticate(TestUuids.of("AnotherGuy"));
        Recorder first = PasswordCommandTestSupport.player("OfflineGuy", "203.0.113.1");
        Recorder rotated = PasswordCommandTestSupport.player("AnotherGuy", "203.0.113.1");

        assertTrue(limited.onCommand(first.player(), null, "changepassword",
            new String[]{"wrongold", "newsecret"}));
        assertTrue(limited.onCommand(rotated.player(), null, "changepassword",
            new String[]{"wrongold", "newsecret"}));

        assertTrue(first.said("incorrect"), first.transcript());
        assertTrue(rotated.said("Too many attempts"), rotated.transcript());
        assertFalse(rotated.said("incorrect"), rotated.transcript());
    }

    @Test
    void globalBudgetBlocksNewIpsAfterExhaustion() {
        RateBudget budget = new RateBudget(1, Duration.ofMinutes(10), 100, Duration.ofMinutes(1));
        ChangepasswordCommand limited =
            new ChangepasswordCommand(TestPlugin.create(), Runnable::run, storage, state, budget);
        state.authenticate(TestUuids.of("OfflineGuy"));
        state.authenticate(TestUuids.of("AnotherGuy"));
        Recorder first = PasswordCommandTestSupport.player("OfflineGuy", "203.0.113.1");
        Recorder second = PasswordCommandTestSupport.player("AnotherGuy", "203.0.113.2");

        assertTrue(limited.onCommand(first.player(), null, "changepassword",
            new String[]{"wrongold", "newsecret"}));
        assertTrue(limited.onCommand(second.player(), null, "changepassword",
            new String[]{"wrongold", "newsecret"}));

        assertTrue(second.said("Too many attempts"), second.transcript());
        assertFalse(second.said("incorrect"), second.transcript());
    }

    @Test
    void sameOldAndNewPasswordIsRejectedWithoutChangingThePassword() throws Exception {
        state.authenticate(TestUuids.of("OfflineGuy"));
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy");

        assertTrue(command.onCommand(player.player(), null, "changepassword",
            new String[]{"secret12", "secret12"}));

        assertTrue(player.said("must be different"), player.transcript());
        assertFalse(player.said("password changed"), player.transcript());
        assertTrue(storage.verifyPassword("OfflineGuy", "secret12").get());

        // Rejected before storage: an equal-but-wrong pair must not report an incorrect current password.
        Recorder second = PasswordCommandTestSupport.player("OfflineGuy");
        assertTrue(command.onCommand(second.player(), null, "changepassword",
            new String[]{"wrongold", "wrongold"}));
        assertTrue(second.said("must be different"), second.transcript());
        assertFalse(second.said("incorrect"), second.transcript());
        assertTrue(storage.verifyPassword("OfflineGuy", "secret12").get());
    }

    @Test
    void globalRejectionLeavesIpBudgetUnspent() throws Exception {
        storage.registerPlayer("OtherGuy", "secret12").get();
        // Short global window, long IP window: after the global window lapses, a retry from
        // the rejected IP passes only if the global rejection did not spend its IP token.
        RateBudget budget = new RateBudget(1, Duration.ofSeconds(2), 1, Duration.ofMinutes(10));
        ChangepasswordCommand limited =
            new ChangepasswordCommand(TestPlugin.create(), Runnable::run, storage, state, budget);
        state.authenticate(TestUuids.of("OfflineGuy"));
        state.authenticate(TestUuids.of("OtherGuy"));
        Recorder first = PasswordCommandTestSupport.player("OfflineGuy", "203.0.113.1");
        Recorder second = PasswordCommandTestSupport.player("OtherGuy", "203.0.113.2");

        assertTrue(limited.onCommand(first.player(), null, "changepassword",
            new String[]{"wrongold", "newsecret"}));
        assertTrue(first.said("incorrect"), first.transcript());
        assertTrue(limited.onCommand(second.player(), null, "changepassword",
            new String[]{"secret12", "newsecret"}));
        assertTrue(second.said("Too many attempts"), second.transcript());
        assertTrue(storage.verifyPassword("OtherGuy", "secret12").get());
        assertFalse(storage.verifyPassword("OtherGuy", "newsecret").get());

        Thread.sleep(2100);

        assertTrue(limited.onCommand(second.player(), null, "changepassword",
            new String[]{"secret12", "newsecret"}));
        assertTrue(second.said("password changed"), second.transcript());
        assertTrue(storage.verifyPassword("OtherGuy", "newsecret").get());
    }

    @Test
    void expiredFailuresAndIpFailuresAreSweptOnceMapsGrowPastThreshold() throws Exception {
        state.authenticate(TestUuids.of("OfflineGuy"));
        ConcurrentMap<String, Object> failures = failuresOf(command, "failures");
        ConcurrentMap<String, Object> ipFailures = failuresOf(command, "ipFailures");
        Instant expired = Instant.now().minus(Duration.ofSeconds(120));
        for (int index = 0; index <= 128; index++) {
            failures.put("expired" + index, failureEntry(expired));
            ipFailures.put("198.51.100." + index, failureEntry(expired));
        }
        failures.put("freshguy", failureEntry(Instant.now()));
        ipFailures.put("203.0.113.99", failureEntry(Instant.now()));
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy", "203.0.113.1");

        assertTrue(command.onCommand(player.player(), null, "changepassword",
            new String[]{"wrongold", "newsecret"}));

        assertFalse(failures.containsKey("expired0"));
        assertFalse(failures.containsKey("expired128"));
        assertFalse(ipFailures.containsKey("198.51.100.0"));
        assertFalse(ipFailures.containsKey("198.51.100.128"));
        assertTrue(failures.containsKey("freshguy"), "unexpired entries survive the sweep");
        assertTrue(ipFailures.containsKey("203.0.113.99"), "unexpired entries survive the sweep");
        assertTrue(failures.containsKey("offlineguy"), "the triggering failure is recorded");
        assertTrue(ipFailures.containsKey("203.0.113.1"), "the triggering failure is recorded");
        assertEquals(2, failures.size(), failures.keySet().toString());
        assertEquals(2, ipFailures.size(), ipFailures.keySet().toString());
    }

    @SuppressWarnings("unchecked")
    private static ConcurrentMap<String, Object> failuresOf(ChangepasswordCommand target, String fieldName)
            throws Exception {
        Field field = ChangepasswordCommand.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        Object tracker = field.get(target);
        Field map = FailureTracker.class.getDeclaredField("failures");
        map.setAccessible(true);
        return (ConcurrentMap<String, Object>) map.get(tracker);
    }

    private static Object failureEntry(Instant firstAt) throws Exception {
        Class<?> type = Class.forName(FailureTracker.class.getName() + "$Failures");
        var constructor = type.getDeclaredConstructor(int.class, Instant.class);
        constructor.setAccessible(true);
        return constructor.newInstance(1, firstAt);
    }
}
