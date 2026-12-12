package com.hizeric.logincore.command;

import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.TestUuids;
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
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoginCommandTest {

    @TempDir
    Path temporaryDirectory;

    private Storage storage;
    private AuthState state;
    private LoginCommand command;

    @BeforeEach
    void setUp() throws Exception {
        storage = new Storage(temporaryDirectory.resolve("login.db"));
        storage.registerPlayer("OfflineGuy", "secret12").get();
        state = new AuthState();
        command = new LoginCommand(TestPlugin.create(), Runnable::run, storage, state, player -> true,
            PasswordCommandTestSupport.permissiveBudget());
    }

    @AfterEach
    void tearDown() {
        storage.close();
    }

    @Test
    void correctPasswordAuthenticatesAndPersistsLogin() {
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy");

        assertTrue(command.onCommand(player.player(), null, "login", new String[]{"secret12"}));

        assertTrue(state.isAuthenticated(TestUuids.of("offlineguy")));
        assertTrue(player.said("logged in"), player.transcript());
        assertTrue(player.kicks().isEmpty());
    }

    @Test
    void rejectedPasswordHookSkipsGrantAndSuccessMessage() throws Exception {
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy");
        AtomicReference<Integer> flagDuringHook = new AtomicReference<>();
        LoginCommand hooked = new LoginCommand(TestPlugin.create(), Runnable::run, storage, state,
            candidate -> {
                flagDuringHook.set(captureLoggedFlag(candidate.getName()));
                return false;
            }, PasswordCommandTestSupport.permissiveBudget());

        assertTrue(hooked.onCommand(player.player(), null, "login", new String[]{"secret12"}));

        assertEquals(0, flagDuringHook.get(),
            "setLoggedIn must not run before the hook grants access (no transient flag)");
        assertFalse(state.isAuthenticated(TestUuids.of("offlineguy")));
        assertTrue(player.transcript().isEmpty(), player.transcript());
        assertEquals(0, loggedFlag("OfflineGuy"),
            "a rejected password hook must not leave the account row flagged as logged in");
    }

    @Test
    void loggedInFlagIsPersistedOnlyAfterSuccessfulHook() throws Exception {
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy");
        AtomicReference<Integer> flagDuringHook = new AtomicReference<>();
        LoginCommand hooked = new LoginCommand(TestPlugin.create(), Runnable::run, storage, state,
            candidate -> {
                flagDuringHook.set(captureLoggedFlag(candidate.getName()));
                return true;
            }, PasswordCommandTestSupport.permissiveBudget());

        assertTrue(hooked.onCommand(player.player(), null, "login", new String[]{"secret12"}));

        assertEquals(0, flagDuringHook.get(),
            "the logged-in flag must still be unset while the hook runs");
        assertEquals(1, loggedFlag("OfflineGuy"),
            "a successful hook persists the logged-in flag");
        assertTrue(state.isAuthenticated(TestUuids.of("offlineguy")));
        assertTrue(player.said("You are now logged in"), player.transcript());
    }

    @Test
    void throwingPasswordHookLeavesNoLoggedInFlagAndSendsGenericError() throws Exception {
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy");
        AtomicReference<Integer> flagDuringHook = new AtomicReference<>();
        LoginCommand hooked = new LoginCommand(TestPlugin.create(), Runnable::run, storage, state,
            candidate -> {
                flagDuringHook.set(captureLoggedFlag(candidate.getName()));
                throw new IllegalStateException("<red>INJECTED</red>");
            }, PasswordCommandTestSupport.permissiveBudget());

        assertTrue(hooked.onCommand(player.player(), null, "login", new String[]{"secret12"}));

        assertEquals(0, flagDuringHook.get(),
            "a throwing hook must not have set the logged-in flag first (no transient call to roll back)");
        assertFalse(state.isAuthenticated(TestUuids.of("offlineguy")));
        assertEquals(0, loggedFlag("OfflineGuy"),
            "a throwing password hook must not leave the account row flagged as logged in");
        assertTrue(player.said("Login failed. Please try again."), player.transcript());
        assertFalse(player.said("INJECTED"), player.transcript());
        assertFalse(player.said("You are now logged in"), player.transcript());
    }

    private Integer captureLoggedFlag(String name) {
        try {
            return loggedFlag(name);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Test
    void lowercasePremiumClassificationRejectsPasswordLogin() throws Exception {
        storage.registerPlayer("PremiumGuy", "secret12").get();
        PasswordCommandTestSupport.storeRawClassification(
            temporaryDirectory.resolve("login.db"), "PremiumGuy", "premium");
        assertEquals("premium", storage.classification("PremiumGuy").get().orElseThrow());
        Recorder player = PasswordCommandTestSupport.player("PremiumGuy");

        assertTrue(command.onCommand(player.player(), null, "login", new String[]{"secret12"}));

        assertFalse(state.isAuthenticated(TestUuids.of("premiumguy")));
        assertTrue(player.said("Incorrect password. 4 attempts remaining."), player.transcript());
        assertFalse(player.transcript().toLowerCase().contains("premium"), player.transcript());
    }

    @Test
    void controlCharactersInPasswordAreRejectedBeforeWork() {
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy");

        assertTrue(command.onCommand(player.player(), null, "login", new String[]{"secret\n12"}));

        assertFalse(state.isAuthenticated(TestUuids.of("offlineguy")));
        assertTrue(player.said("Invalid password"), player.transcript());
    }

    @Test
    void passwordHookIsInvokedOffMainThread() throws Exception {
        ExecutorService workers = Executors.newSingleThreadExecutor(task -> new Thread(task, "login-worker"));
        try {
            AtomicReference<String> hookThread = new AtomicReference<>();
            CountDownLatch hookCalled = new CountDownLatch(1);
            LoginCommand offloaded = new LoginCommand(TestPlugin.create(), workers, storage, state, candidate -> {
                hookThread.set(Thread.currentThread().getName());
                hookCalled.countDown();
                return true;
            }, PasswordCommandTestSupport.permissiveBudget());
            Recorder player = PasswordCommandTestSupport.player("OfflineGuy");

            assertTrue(offloaded.onCommand(player.player(), null, "login", new String[]{"secret12"}));
            assertTrue(hookCalled.await(5, TimeUnit.SECONDS), "the password hook must run on the worker");
            assertEquals("login-worker", hookThread.get());
        } finally {
            workers.shutdownNow();
        }
    }

    private int loggedFlag(String name) throws Exception {
        Class.forName("org.sqlite.JDBC");
        try (Connection connection = DriverManager.getConnection(
                "jdbc:sqlite:" + temporaryDirectory.resolve("login.db").toAbsolutePath());
             PreparedStatement statement = connection.prepareStatement(
                 "SELECT isLogged FROM accounts WHERE username = ? COLLATE NOCASE")) {
            statement.setString(1, name);
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next(), "account row must exist for " + name);
                return result.getInt("isLogged");
            }
        }
    }

    @Test
    void wrongPasswordDoesNotAuthenticate() {
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy");

        assertTrue(command.onCommand(player.player(), null, "login", new String[]{"wrongpass"}));

        assertFalse(state.isAuthenticated(TestUuids.of("offlineguy")));
        assertTrue(player.said("attempts remaining"), player.transcript());
        assertTrue(player.kicks().isEmpty());
    }

    @Test
    void fiveFailuresWithinWindowKickAndKeepTheCounter() {
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy");

        for (int attempt = 1; attempt <= 5; attempt++) {
            assertTrue(command.onCommand(player.player(), null, "login", new String[]{"wrongpass"}));
            assertEquals(attempt < 5 ? 0 : 1, player.kicks().size(), player.transcript());
        }

        assertFalse(state.isAuthenticated(TestUuids.of("offlineguy")));
        assertEquals(1, player.kicks().size());
        assertEquals("Too many failed login attempts. Reconnect and try again.", player.kicks().get(0));
        assertEquals(4, player.messages().size(), player.transcript());
        for (int attempt = 1; attempt <= 4; attempt++) {
            assertEquals("Incorrect password. " + (5 - attempt) + " attempts remaining.",
                player.messages().get(attempt - 1), player.transcript());
        }
    }

    @Test
    void reconnectWithinWindowDoesNotGrantFiveNewGuesses() {
        Recorder first = PasswordCommandTestSupport.player("OfflineGuy");
        for (int attempt = 0; attempt < 5; attempt++) {
            command.onCommand(first.player(), null, "login", new String[]{"wrongpass"});
        }
        assertEquals(1, first.kicks().size());

        Recorder reconnected = PasswordCommandTestSupport.player("OfflineGuy");
        assertTrue(command.onCommand(reconnected.player(), null, "login", new String[]{"wrongpass"}));

        assertEquals(1, reconnected.kicks().size(),
            "one wrong password right after a kick must be kicked, not start a fresh 5-guess window");
        assertEquals("Too many failed login attempts. Reconnect and try again.", reconnected.kicks().get(0));
        assertTrue(reconnected.messages().isEmpty(), reconnected.transcript());
    }

    @Test
    void correctPasswordOnSixthAttemptAfterKickIsRefused() {
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy", "203.0.113.1");
        for (int attempt = 0; attempt < 5; attempt++) {
            command.onCommand(player.player(), null, "login", new String[]{"wrongpass"});
        }
        assertEquals(1, player.kicks().size());

        // Fresh reconnect/IP: the lockout is keyed by normalized name, so even the
        // correct password is refused until the failure window lapses (#13).
        Recorder reconnected = PasswordCommandTestSupport.player("OfflineGuy", "198.51.100.7");
        assertTrue(command.onCommand(reconnected.player(), null, "login", new String[]{"secret12"}));

        assertFalse(state.isAuthenticated(TestUuids.of("offlineguy")));
        assertEquals(1, reconnected.kicks().size(), reconnected.transcript());
        assertEquals("Too many failed login attempts. Reconnect and try again.", reconnected.kicks().get(0));
        assertTrue(reconnected.messages().isEmpty(), reconnected.transcript());
    }

    @Test
    void lockedOutSixthAttemptNeverReachesPasswordVerification() throws Exception {
        // Storage runs BCrypt verification on its workers executor (one task per
        // verifyPassword call), so counting submitted tasks proves whether the
        // locked-out sixth attempt ever reaches verification (#13).
        AtomicInteger bcryptTasks = new AtomicInteger();
        java.util.concurrent.Executor countingWorkers = task -> {
            bcryptTasks.incrementAndGet();
            task.run();
        };
        try (Storage countingStorage = new Storage(
                temporaryDirectory.resolve("counting.db"), Duration.ofDays(7), countingWorkers)) {
            countingStorage.registerPlayer("OfflineGuy", "secret12").get();
            bcryptTasks.set(0); // registration hashing runs on the same workers
            AuthState countingState = new AuthState();
            LoginCommand countingCommand = new LoginCommand(TestPlugin.create(), Runnable::run,
                countingStorage, countingState, candidate -> true,
                PasswordCommandTestSupport.permissiveBudget());
            Recorder player = PasswordCommandTestSupport.player("OfflineGuy", "203.0.113.1");
            for (int attempt = 0; attempt < 5; attempt++) {
                countingCommand.onCommand(player.player(), null, "login", new String[]{"wrongpass"});
            }
            assertEquals(5, bcryptTasks.get(), "each failed attempt runs one BCrypt verification");

            Recorder reconnected = PasswordCommandTestSupport.player("OfflineGuy", "198.51.100.7");
            assertTrue(countingCommand.onCommand(reconnected.player(), null, "login", new String[]{"secret12"}));

            assertEquals(5, bcryptTasks.get(),
                "the locked-out sixth attempt must not reach BCrypt verification");
            assertFalse(countingState.isAuthenticated(TestUuids.of("offlineguy")));
            assertEquals(1, reconnected.kicks().size(), reconnected.transcript());
            assertEquals("Too many failed login attempts. Reconnect and try again.", reconnected.kicks().get(0));
        }
    }

    @Test
    void premiumClassificationRejectsPasswordLogin() throws Exception {
        storage.setClassification("PremiumGuy", "PREMIUM").get();
        storage.registerPlayer("PremiumGuy", "secret12").get();
        Recorder player = PasswordCommandTestSupport.player("PremiumGuy");

        assertTrue(command.onCommand(player.player(), null, "login", new String[]{"secret12"}));

        assertFalse(state.isAuthenticated(TestUuids.of("premiumguy")));
        // #32: the premium refusal is pre-proof, so it must read exactly like a wrong
        // password, including recording the failure (first probe: 4 remaining).
        assertEquals(1, player.messages().size(), player.transcript());
        assertEquals("Incorrect password. 4 attempts remaining.", player.messages().get(0), player.transcript());
        assertFalse(player.transcript().toLowerCase().contains("premium"), player.transcript());
    }

    @Test
    void premiumRefusalsDecrementBudgetKickAtLimitAndRunDummyVerify() throws Exception {
        // #32 round 1: a premium refusal records a failure exactly like a wrong password,
        // so successive probes decrement the remaining budget and lock the name out.
        // The dummy BCrypt verify still runs before recording on each unlocked probe
        // (same counting-workers seam as the #13 test); once locked, probes fast-refuse.
        AtomicInteger bcryptTasks = new AtomicInteger();
        java.util.concurrent.Executor countingWorkers = task -> {
            bcryptTasks.incrementAndGet();
            task.run();
        };
        try (Storage countingStorage = new Storage(
                temporaryDirectory.resolve("premium-dummy.db"), Duration.ofDays(7), countingWorkers)) {
            countingStorage.setClassification("PremiumGuy", "PREMIUM").get();
            countingStorage.registerPlayer("PremiumGuy", "secret12").get();
            bcryptTasks.set(0);
            AuthState countingState = new AuthState();
            LoginCommand countingCommand = new LoginCommand(TestPlugin.create(), Runnable::run,
                countingStorage, countingState, candidate -> true,
                PasswordCommandTestSupport.permissiveBudget());
            Recorder player = PasswordCommandTestSupport.player("PremiumGuy", "203.0.113.1");
            for (int attempt = 0; attempt < 6; attempt++) {
                assertTrue(countingCommand.onCommand(player.player(), null, "login", new String[]{"secret12"}));
            }

            assertEquals(java.util.List.of(
                    "Incorrect password. 4 attempts remaining.",
                    "Incorrect password. 3 attempts remaining.",
                    "Incorrect password. 2 attempts remaining.",
                    "Incorrect password. 1 attempts remaining."),
                player.messages(), player.transcript());
            assertEquals(2, player.kicks().size(),
                "the fifth probe reaches the limit and kicks; the sixth is lockout-refused: "
                    + player.transcript());
            assertTrue(player.kicks().stream()
                    .allMatch(kick -> kick.equals("Too many failed login attempts. Reconnect and try again.")),
                player.transcript());
            assertEquals(5, bcryptTasks.get(),
                "unlocked premium probes each run one dummy verify; the locked sixth must not reach BCrypt");
            assertFalse(countingState.isAuthenticated(TestUuids.of("premiumguy")),
                "a premium name never password-authenticates, even with the stored password");
        }
    }

    @Test
    void tabCompletionNeverSuggestsPasswords() {
        assertTrue(command.onTabComplete(PasswordCommandTestSupport.player("OfflineGuy").player(), null,
            "login", new String[]{""}).isEmpty());
    }

    @Test
    void perIpBudgetBlocksRotatedUsernames() {
        RateBudget budget = new RateBudget(100, Duration.ofMinutes(10), 1, Duration.ofMinutes(1));
        LoginCommand limited = new LoginCommand(TestPlugin.create(), Runnable::run, storage, state,
            candidate -> true, budget);
        Recorder first = PasswordCommandTestSupport.player("OfflineGuy", "203.0.113.1");
        Recorder rotated = PasswordCommandTestSupport.player("RotatedGuy", "203.0.113.1");

        assertTrue(limited.onCommand(first.player(), null, "login", new String[]{"wrongpass"}));
        assertTrue(limited.onCommand(rotated.player(), null, "login", new String[]{"secret12"}));

        assertTrue(first.said("attempts remaining"), first.transcript());
        assertTrue(rotated.said("Too many attempts"), rotated.transcript());
        assertFalse(rotated.said("logged in"), rotated.transcript());
        assertFalse(state.isAuthenticated(TestUuids.of("rotatedguy")));
    }

    @Test
    void globalBudgetBlocksNewIpsAfterExhaustion() throws Exception {
        storage.registerPlayer("OtherGuy", "secret12").get();
        RateBudget budget = new RateBudget(1, Duration.ofMinutes(10), 100, Duration.ofMinutes(1));
        LoginCommand limited = new LoginCommand(TestPlugin.create(), Runnable::run, storage, state,
            candidate -> true, budget);
        Recorder first = PasswordCommandTestSupport.player("OfflineGuy", "203.0.113.1");
        Recorder second = PasswordCommandTestSupport.player("OtherGuy", "203.0.113.2");

        assertTrue(limited.onCommand(first.player(), null, "login", new String[]{"wrongpass"}));
        assertTrue(limited.onCommand(second.player(), null, "login", new String[]{"secret12"}));

        assertTrue(second.said("Too many attempts"), second.transcript());
        assertFalse(state.isAuthenticated(TestUuids.of("otherguy")));
        assertFalse(second.said("logged in"), second.transcript());
    }

    @Test
    void alreadyAuthenticatedPlayerShortCircuitsBeforeRateBudget() throws Exception {
        storage.registerPlayer("OtherGuy", "secret12").get();
        RateBudget budget = new RateBudget(1, Duration.ofMinutes(10), 100, Duration.ofMinutes(1));
        LoginCommand limited = new LoginCommand(TestPlugin.create(), Runnable::run, storage, state,
            candidate -> true, budget);
        state.authenticate(TestUuids.of("offlineguy"));
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy");

        assertTrue(limited.onCommand(player.player(), null, "login", new String[]{"secret12"}));

        assertTrue(player.said("already logged in"), player.transcript());
        assertFalse(player.said("You are now logged in"), player.transcript());

        // The single global token must be untouched: another player can still spend it.
        Recorder other = PasswordCommandTestSupport.player("OtherGuy");
        assertTrue(limited.onCommand(other.player(), null, "login", new String[]{"secret12"}));
        assertTrue(state.isAuthenticated(TestUuids.of("otherguy")), other.transcript());
        assertTrue(other.said("You are now logged in"), other.transcript());
    }

    @Test
    void globalRejectionLeavesIpBudgetUnspent() throws Exception {
        storage.registerPlayer("OtherGuy", "secret12").get();
        // Short global window, long IP window: after the global window lapses, a retry from
        // the rejected IP passes only if the global rejection did not spend its IP token.
        RateBudget budget = new RateBudget(1, Duration.ofSeconds(2), 1, Duration.ofMinutes(10));
        LoginCommand limited = new LoginCommand(TestPlugin.create(), Runnable::run, storage, state,
            candidate -> true, budget);
        Recorder first = PasswordCommandTestSupport.player("OfflineGuy", "203.0.113.1");
        Recorder second = PasswordCommandTestSupport.player("OtherGuy", "203.0.113.2");

        assertTrue(limited.onCommand(first.player(), null, "login", new String[]{"wrongpass"}));
        assertTrue(first.said("attempts remaining"), first.transcript());
        assertTrue(limited.onCommand(second.player(), null, "login", new String[]{"secret12"}));
        assertTrue(second.said("Too many attempts"), second.transcript());
        assertFalse(state.isAuthenticated(TestUuids.of("otherguy")));

        Thread.sleep(2100);

        assertTrue(limited.onCommand(second.player(), null, "login", new String[]{"secret12"}));
        assertTrue(state.isAuthenticated(TestUuids.of("otherguy")), second.transcript());
        assertTrue(second.said("You are now logged in"), second.transcript());
    }

    @Test
    void expiredFailuresAreSweptOnceMapGrowsPastThreshold() throws Exception {
        ConcurrentMap<String, Object> failures = failuresOf(command);
        Instant expired = Instant.now().minus(Duration.ofSeconds(120));
        for (int index = 0; index <= 128; index++) {
            failures.put("expired" + index, failureEntry(expired));
        }
        failures.put("freshguy", failureEntry(Instant.now()));
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy");

        assertTrue(command.onCommand(player.player(), null, "login", new String[]{"wrongpass"}));

        assertFalse(failures.containsKey("expired0"));
        assertFalse(failures.containsKey("expired128"));
        assertTrue(failures.containsKey("freshguy"), "unexpired entries survive the sweep");
        assertTrue(failures.containsKey("offlineguy"), "the triggering failure is recorded");
        assertEquals(2, failures.size(), failures.keySet().toString());
    }

    @SuppressWarnings("unchecked")
    private static ConcurrentMap<String, Object> failuresOf(LoginCommand target) throws Exception {
        Field serviceField = LoginCommand.class.getDeclaredField("authService");
        serviceField.setAccessible(true);
        Object service = serviceField.get(target);
        Field field = service.getClass().getDeclaredField("failures");
        field.setAccessible(true);
        Object tracker = field.get(service);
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
