package com.hizeric.logincore.command;

import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.TestUuids;
import com.hizeric.logincore.command.PasswordCommandTestSupport.MutablePlayer;
import com.hizeric.logincore.command.PasswordCommandTestSupport.Recorder;
import com.hizeric.logincore.mojang.LookupResult;
import com.hizeric.logincore.mojang.RateBudget;
import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.storage.Storage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RegisterCommandTest {

    @TempDir
    Path temporaryDirectory;

    private Storage storage;
    private AuthState state;
    private RegisterCommand command;

    @BeforeEach
    void setUp() throws Exception {
        storage = new Storage(temporaryDirectory.resolve("register.db"));
        state = new AuthState();
        command = commandWithLookup((name, ip) -> LookupResult.notPremium());
    }

    @AfterEach
    void tearDown() {
        storage.close();
    }

    private RegisterCommand commandWithLookup(BiFunction<String, String, LookupResult> lookup) {
        return new RegisterCommand(TestPlugin.create(), Runnable::run, storage, state, "ENFORCE", lookup,
            PasswordCommandTestSupport.permissiveBudget());
    }

    @Test
    void registersOfflineAccountAndAutoLogsIn() throws Exception {
        storage.setClassification("OfflineGuy", "OFFLINE").get();
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy");

        assertTrue(command.onCommand(player.player(), null, "register", new String[]{"secret12", "secret12"}));

        assertTrue(state.isAuthenticated(TestUuids.of("offlineguy")));
        assertTrue(storage.verifyPassword("OFFLINEGUY", "secret12").get());
        assertTrue(player.said("registered"), player.transcript());
    }

    @Test
    void registrationDisabledRefusesRegistration() throws Exception {
        var plugin = TestPlugin.create();
        var config = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(
            java.io.Reader.class.cast(java.nio.file.Files.newBufferedReader(
                java.nio.file.Path.of("src/main/resources/config.yml"), java.nio.charset.StandardCharsets.UTF_8)));
        config.set("registration.enabled", false);
        var settings = com.hizeric.logincore.config.Settings.from(config, null,
            java.util.logging.Logger.getLogger("test"));
        var service = new com.hizeric.logincore.auth.AuthService(plugin, Runnable::run, storage, state,
            "ENFORCE", (name, ip) -> LookupResult.notPremium(),
            PasswordCommandTestSupport.permissiveBudget(), Runnable::run, true);
        service.setSettingsSupplier(() -> settings);
        var disabledCommand = new RegisterCommand(plugin, state, service);
        Recorder player = PasswordCommandTestSupport.player("DisabledGuy");

        assertTrue(disabledCommand.onCommand(player.player(), null, "register",
            new String[]{"secret12", "secret12"}));

        assertFalse(state.isAuthenticated(TestUuids.of("disabledguy")));
        assertFalse(storage.verifyPassword("DisabledGuy", "secret12").get());
        assertTrue(player.said("Registration is disabled"), player.transcript());
    }

    @Test
    void maxPerIpCapIsReservedAtomicallyBeforeTheWorkerRuns() throws Exception {
        var plugin = TestPlugin.create();
        var config = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(
            java.io.Reader.class.cast(java.nio.file.Files.newBufferedReader(
                java.nio.file.Path.of("src/main/resources/config.yml"), java.nio.charset.StandardCharsets.UTF_8)));
        config.set("registration.max-per-ip", 1);
        var settings = com.hizeric.logincore.config.Settings.from(config, null,
            java.util.logging.Logger.getLogger("test"));
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        var blocker = new java.util.concurrent.CountDownLatch(1);
        try {
            // Occupy the single worker so the first registration cannot complete before the
            // second submission is checked: the cap must be reserved at submit time.
            executor.execute(() -> {
                try {
                    blocker.await();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            });
            var service = new com.hizeric.logincore.auth.AuthService(plugin, executor, storage, state,
                "ENFORCE", (name, ip) -> LookupResult.notPremium(),
                PasswordCommandTestSupport.permissiveBudget(), Runnable::run, true);
            service.setSettingsSupplier(() -> settings);
            var first = PasswordCommandTestSupport.player("FirstGuy");
            var second = PasswordCommandTestSupport.player("SecondGuy");

            service.submitRegister(first.player(), "secret12", "secret12");
            service.submitRegister(second.player(), "secret12", "secret12");

            assertTrue(second.said("Registration limit reached"),
                "the cap must be reserved before the first registration completes: " + second.transcript());
            blocker.countDown();
            long deadline = System.currentTimeMillis() + 5_000;
            while (!storage.isRegistered("FirstGuy").join() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(storage.isRegistered("FirstGuy").join());
            assertFalse(storage.isRegistered("SecondGuy").join(),
                "a registration refused by the cap must never run");
        } finally {
            blocker.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void failedRegistrationWhileCapDisabledDoesNotSpendAPreviousReservation() throws Exception {
        var plugin = TestPlugin.create();
        var cappedConfig = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(
            java.io.Reader.class.cast(java.nio.file.Files.newBufferedReader(
                java.nio.file.Path.of("src/main/resources/config.yml"), java.nio.charset.StandardCharsets.UTF_8)));
        cappedConfig.set("registration.max-per-ip", 1);
        var capped = com.hizeric.logincore.config.Settings.from(cappedConfig, null,
            java.util.logging.Logger.getLogger("test"));
        var uncappedConfig = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(
            java.io.Reader.class.cast(java.nio.file.Files.newBufferedReader(
                java.nio.file.Path.of("src/main/resources/config.yml"), java.nio.charset.StandardCharsets.UTF_8)));
        uncappedConfig.set("registration.max-per-ip", 0);
        var uncapped = com.hizeric.logincore.config.Settings.from(uncappedConfig, null,
            java.util.logging.Logger.getLogger("test"));
        var active = new AtomicReference<>(capped);
        var service = new com.hizeric.logincore.auth.AuthService(plugin, Runnable::run, storage, state,
            "ENFORCE", (name, ip) -> LookupResult.notPremium(),
            PasswordCommandTestSupport.permissiveBudget(), Runnable::run, true);
        service.setSettingsSupplier(active::get);

        var owner = PasswordCommandTestSupport.player("OwnerGuy", "1.2.3.4");
        service.submitRegister(owner.player(), "secret12", "secret12");
        assertTrue(storage.isRegistered("OwnerGuy").join());
        assertTrue(storage.registerPlayer("TakenGuy", "otherpass").join());

        // Cap disabled: this attempt reserves nothing and must release nothing.
        active.set(uncapped);
        var failed = PasswordCommandTestSupport.player("TakenGuy", "1.2.3.4");
        service.submitRegister(failed.player(), "secret12", "secret12");

        // Cap back on: OwnerGuy still holds the only slot for this IP.
        active.set(capped);
        var next = PasswordCommandTestSupport.player("NextGuy", "1.2.3.4");
        service.submitRegister(next.player(), "secret12", "secret12");

        assertTrue(next.said("Registration limit reached"),
            "a failed attempt under a disabled cap must not free a slot it never reserved: "
                + next.transcript());
    }

    @Test
    void mismatchedPasswordsDoNotRegister() throws Exception {
        Recorder player = PasswordCommandTestSupport.player("MismatchGuy");

        assertTrue(command.onCommand(player.player(), null, "register", new String[]{"secret12", "secret13"}));

        assertFalse(state.isAuthenticated(TestUuids.of("mismatchguy")));
        assertFalse(storage.verifyPassword("MismatchGuy", "secret12").get());
        assertTrue(player.said("do not match"), player.transcript());
    }

    @Test
    void shortAndOversizedPasswordsAreRejected() throws Exception {
        Recorder shortPlayer = PasswordCommandTestSupport.player("ShortGuy");
        assertTrue(command.onCommand(shortPlayer.player(), null, "register", new String[]{"short", "short"}));
        assertFalse(storage.verifyPassword("ShortGuy", "short").get());
        assertTrue(shortPlayer.said("6 and 72 bytes"), shortPlayer.transcript());

        String tooLong = "x".repeat(73);
        Recorder longPlayer = PasswordCommandTestSupport.player("LongGuy");
        assertTrue(command.onCommand(longPlayer.player(), null, "register", new String[]{tooLong, tooLong}));
        assertFalse(storage.verifyPassword("LongGuy", tooLong).get());
        assertTrue(longPlayer.said("6 and 72 bytes"), longPlayer.transcript());
    }

    @Test
    void alreadyRegisteredNameIsNotOverwrittenOrAutoLoggedIn() throws Exception {
        storage.registerPlayer("ExistingGuy", "oldpass1").get();
        Recorder player = PasswordCommandTestSupport.player("ExistingGuy");

        assertTrue(command.onCommand(player.player(), null, "register", new String[]{"newpass1", "newpass1"}));

        assertFalse(state.isAuthenticated(TestUuids.of("existingguy")));
        assertTrue(storage.verifyPassword("ExistingGuy", "oldpass1").get());
        assertFalse(storage.verifyPassword("ExistingGuy", "newpass1").get());
        // #32: existence is pre-proof here, so the refusal is the generic registration failure.
        assertTrue(player.said("Registration failed. Please try again."), player.transcript());
        assertFalse(player.said("already registered"), player.transcript());
    }

    @Test
    void premiumClassificationRejectsRegistration() throws Exception {
        storage.setClassification("PremiumGuy", "PREMIUM").get();
        Recorder player = PasswordCommandTestSupport.player("PremiumGuy");

        assertTrue(command.onCommand(player.player(), null, "register", new String[]{"secret12", "secret12"}));

        assertFalse(state.isAuthenticated(TestUuids.of("premiumguy")));
        assertFalse(storage.verifyPassword("PremiumGuy", "secret12").get());
        assertTrue(player.said("Registration failed. Please try again."), player.transcript());
        assertFalse(player.transcript().toLowerCase().contains("premium"), player.transcript());
    }

    @Test
    void unclassifiedRegistrationRequiresNotPremiumLookup() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        command = commandWithLookup((name, ip) -> {
            calls.incrementAndGet();
            return LookupResult.notPremium();
        });
        Recorder player = PasswordCommandTestSupport.player("FreshGuy");

        assertTrue(command.onCommand(player.player(), null, "register", new String[]{"secret12", "secret12"}));

        assertEquals(1, calls.get());
        assertTrue(storage.verifyPassword("FRESHGUY", "secret12").get());
        assertTrue(state.isAuthenticated(TestUuids.of("freshguy")));
        assertEquals("OFFLINE", storage.classification("FreshGuy").get().orElseThrow());
        assertTrue(player.said("registered"), player.transcript());
    }

    @Test
    void premiumLookupRefusesUnclassifiedRegistration() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        command = commandWithLookup((name, ip) -> {
            calls.incrementAndGet();
            return LookupResult.premium(UUID.randomUUID(), "Real");
        });
        Recorder player = PasswordCommandTestSupport.player("Namesake");

        assertTrue(command.onCommand(player.player(), null, "register", new String[]{"secret12", "secret12"}));

        assertEquals(1, calls.get());
        assertFalse(storage.verifyPassword("Namesake", "secret12").get());
        assertTrue(storage.classification("Namesake").get().isEmpty());
        assertFalse(state.isAuthenticated(TestUuids.of("namesake")));
        assertTrue(player.said("Registration failed. Please try again."), player.transcript());
        assertFalse(player.transcript().toLowerCase().contains("premium"), player.transcript());
    }

    @Test
    void unknownLookupRefusesUnclassifiedRegistration() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        command = commandWithLookup((name, ip) -> {
            calls.incrementAndGet();
            return LookupResult.unknown("timeout");
        });
        Recorder player = PasswordCommandTestSupport.player("TimeoutGuy");

        assertTrue(command.onCommand(player.player(), null, "register", new String[]{"secret12", "secret12"}));

        assertEquals(1, calls.get());
        assertFalse(storage.verifyPassword("TimeoutGuy", "secret12").get());
        assertTrue(storage.classification("TimeoutGuy").get().isEmpty());
        assertFalse(state.isAuthenticated(TestUuids.of("timeoutguy")));
        // #32: an unverifiable name and a confirmed premium name share one generic refusal.
        assertTrue(player.said("Registration failed. Please try again."), player.transcript());
        assertFalse(player.said("Unable to verify"), player.transcript());
    }

    @Test
    void storedPremiumRefusesRegistration() throws Exception {
        storage.setClassification("PremiumGuy", "PREMIUM").get();
        AtomicInteger calls = new AtomicInteger();
        command = commandWithLookup((name, ip) -> {
            calls.incrementAndGet();
            return LookupResult.notPremium();
        });
        Recorder player = PasswordCommandTestSupport.player("PremiumGuy");

        assertTrue(command.onCommand(player.player(), null, "register", new String[]{"secret12", "secret12"}));

        assertEquals(0, calls.get());
        assertFalse(storage.verifyPassword("PremiumGuy", "secret12").get());
        assertEquals("PREMIUM", storage.classification("PremiumGuy").get().orElseThrow());
        assertFalse(state.isAuthenticated(TestUuids.of("premiumguy")));
        assertTrue(player.said("Registration failed. Please try again."), player.transcript());
        assertFalse(player.transcript().toLowerCase().contains("premium"), player.transcript());
    }

    @Test
    void storedOfflineRegistrationSucceedsWithoutLookup() throws Exception {
        storage.setClassification("OfflineGuy", "OFFLINE").get();
        AtomicInteger calls = new AtomicInteger();
        command = commandWithLookup((name, ip) -> {
            calls.incrementAndGet();
            return LookupResult.notPremium();
        });
        Recorder player = PasswordCommandTestSupport.player("OfflineGuy");

        assertTrue(command.onCommand(player.player(), null, "register", new String[]{"secret12", "secret12"}));

        assertEquals(0, calls.get());
        assertTrue(storage.verifyPassword("OfflineGuy", "secret12").get());
        assertEquals("OFFLINE", storage.classification("OfflineGuy").get().orElseThrow());
    }

    // Issue #15 ruling (supersedes the old "SHADOW mode must not look up names" pin):
    // SHADOW /register DOES look up the name, but never blocks on uncertainty — it refuses
    // only a confirmed PREMIUM name. UNKNOWN (outage/timeout) and NOT_PREMIUM both register,
    // still without committing a classification row (trial-mode behaviour is unchanged).

    @Test
    void shadowModeLooksUpButAllowsUnclassifiedRegistrationWhenLookupIsUnknown() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        command = new RegisterCommand(TestPlugin.create(), Runnable::run, storage, state, "SHADOW",
            (name, ip) -> {
                calls.incrementAndGet();
                return LookupResult.unknown("timeout");
            }, PasswordCommandTestSupport.permissiveBudget());
        Recorder player = PasswordCommandTestSupport.player("ShadowGuy");

        assertTrue(command.onCommand(player.player(), null, "register", new String[]{"secret12", "secret12"}));

        assertEquals(1, calls.get(), "SHADOW registration must look the name up (#15)");
        assertTrue(storage.verifyPassword("ShadowGuy", "secret12").get());
        assertTrue(storage.classification("ShadowGuy").get().isEmpty());
        assertTrue(state.isAuthenticated(TestUuids.of("shadowguy")));
    }

    @Test
    void shadowPremiumLookupRefusesUnclassifiedRegistration() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        command = new RegisterCommand(TestPlugin.create(), Runnable::run, storage, state, "SHADOW",
            (name, ip) -> {
                calls.incrementAndGet();
                return LookupResult.premium(UUID.randomUUID(), "Real");
            }, PasswordCommandTestSupport.permissiveBudget());
        Recorder player = PasswordCommandTestSupport.player("ShadowVictim");

        assertTrue(command.onCommand(player.player(), null, "register", new String[]{"secret12", "secret12"}));

        assertEquals(1, calls.get(), "SHADOW registration must look the name up (#15)");
        assertFalse(storage.verifyPassword("ShadowVictim", "secret12").get(),
            "no registration row may be created for a confirmed premium name");
        assertTrue(storage.classification("ShadowVictim").get().isEmpty());
        assertFalse(state.isAuthenticated(TestUuids.of("shadowvictim")));
        assertTrue(player.said("Registration failed. Please try again."), player.transcript());
        assertFalse(player.transcript().toLowerCase().contains("premium"), player.transcript());
    }

    @Test
    void nullAddressUsesSentinelBucketAndStillLooksUp() throws Exception {
        AtomicReference<String> seenIp = new AtomicReference<>();
        command = commandWithLookup((name, ip) -> {
            seenIp.set(ip);
            return LookupResult.notPremium();
        });
        Recorder player = PasswordCommandTestSupport.player("NoAddressGuy");

        assertTrue(command.onCommand(player.player(), null, "register", new String[]{"secret12", "secret12"}));

        assertEquals(RateBudget.GLOBAL_IP_BUCKET, seenIp.get());
        assertTrue(storage.verifyPassword("NOADDRESSGUY", "secret12").get());
        assertTrue(state.isAuthenticated(TestUuids.of("noaddressguy")));
    }

    @Test
    void lookupFailureUsesGenericPlayerMessage() {
        command = commandWithLookup((name, ip) -> {
            throw new IllegalStateException("<red>INJECTED</red>");
        });
        Recorder player = PasswordCommandTestSupport.player("InjectionGuy");

        assertTrue(command.onCommand(player.player(), null, "register", new String[]{"secret12", "secret12"}));

        assertFalse(state.isAuthenticated(TestUuids.of("injectionguy")));
        assertTrue(player.said("Registration failed. Please try again."), player.transcript());
        assertFalse(player.said("INJECTED"), player.transcript());
    }

    @Test
    void controlCharactersInPasswordAreRejectedBeforeWork() throws Exception {
        Recorder player = PasswordCommandTestSupport.player("ControlGuy");

        assertTrue(command.onCommand(player.player(), null, "register",
            new String[]{"secret\n12", "secret\n12"}));

        assertTrue(player.said("Invalid password"), player.transcript());
        assertFalse(storage.verifyPassword("ControlGuy", "secret\n12").get());
    }

    @Test
    void tabCompletionNeverSuggestsPasswords() {
        assertTrue(command.onTabComplete(PasswordCommandTestSupport.player("OfflineGuy").player(), null,
            "register", new String[]{""}).isEmpty());
    }

    @Test
    void concurrentSecondRegisterIsRefusedBusyAndNeverEntersSecondPath() throws Exception {
        // #37: a second submit while the first registration is queued/in-flight must be
        // refused busy before any lookup/BCrypt/DB work, exactly like /login's guard.
        java.util.List<Runnable> queued = new CopyOnWriteArrayList<>();
        Executor queueingWorkers = queued::add;
        AtomicInteger lookups = new AtomicInteger();
        RegisterCommand queuedCommand = new RegisterCommand(TestPlugin.create(), queueingWorkers, storage, state,
            "ENFORCE", (name, ip) -> {
                lookups.incrementAndGet();
                return LookupResult.notPremium();
            }, PasswordCommandTestSupport.permissiveBudget());
        Recorder player = PasswordCommandTestSupport.player("DoubleGuy");

        assertTrue(queuedCommand.onCommand(player.player(), null, "register",
            new String[]{"secret12", "secret12"}));
        assertEquals(1, queued.size(), "the first registration must be queued exactly once");

        assertTrue(queuedCommand.onCommand(player.player(), null, "register",
            new String[]{"otherpass", "otherpass"}));
        assertEquals(1, queued.size(), "the concurrent second register must not queue a second worker path");
        assertTrue(player.said("already in progress"), player.transcript());

        queued.get(0).run();
        assertEquals(1, lookups.get(), "only the first registration may reach the name lookup");
        assertTrue(storage.verifyPassword("DoubleGuy", "secret12").get());
        assertFalse(storage.verifyPassword("DoubleGuy", "otherpass").get());
        assertTrue(storage.isRegistered("DoubleGuy").get());
    }

    @Test
    void registrationUsesNameSnapshotCapturedAtSubmit() throws Exception {
        // #37: the worker must not re-read the live Player name after submit; mutating it
        // while the first registration is still queued must not redirect the account.
        java.util.List<Runnable> queued = new CopyOnWriteArrayList<>();
        Executor queueingWorkers = queued::add;
        RegisterCommand queuedCommand = new RegisterCommand(TestPlugin.create(), queueingWorkers, storage, state,
            "ENFORCE", (name, ip) -> LookupResult.notPremium(),
            PasswordCommandTestSupport.permissiveBudget());
        MutablePlayer player = PasswordCommandTestSupport.mutablePlayer("SnapshotGuy", "203.0.113.1");

        assertTrue(queuedCommand.onCommand(player.recorder().player(), null, "register",
            new String[]{"secret12", "secret12"}));
        player.name().set("MutatedGuy");
        queued.get(0).run();

        assertTrue(storage.verifyPassword("SnapshotGuy", "secret12").get(),
            "registration must commit under the submit-time name snapshot");
        assertFalse(storage.isRegistered("MutatedGuy").get());
        assertTrue(state.isAuthenticated(TestUuids.of("snapshotguy")));
    }

    @Test
    void perIpBudgetBlocksRotatedRegistrations() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        RateBudget budget = new RateBudget(100, Duration.ofMinutes(10), 1, Duration.ofMinutes(1));
        RegisterCommand limited = new RegisterCommand(TestPlugin.create(), Runnable::run, storage, state,
            "ENFORCE", (name, ip) -> {
                calls.incrementAndGet();
                return LookupResult.notPremium();
            }, budget);
        Recorder first = PasswordCommandTestSupport.player("BudgetGuy", "203.0.113.1");
        Recorder rotated = PasswordCommandTestSupport.player("RotatedGuy", "203.0.113.1");

        assertTrue(limited.onCommand(first.player(), null, "register", new String[]{"secret12", "secret12"}));
        assertTrue(limited.onCommand(rotated.player(), null, "register", new String[]{"secret12", "secret12"}));

        assertEquals(1, calls.get(), "a throttled registration must not perform a name lookup");
        assertTrue(storage.verifyPassword("BUDGETGUY", "secret12").get());
        assertFalse(storage.isRegistered("RotatedGuy").get());
        assertTrue(rotated.said("Too many attempts"), rotated.transcript());
    }

    @Test
    void globalBudgetBlocksNewIpsAfterExhaustion() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        RateBudget budget = new RateBudget(1, Duration.ofMinutes(10), 100, Duration.ofMinutes(1));
        RegisterCommand limited = new RegisterCommand(TestPlugin.create(), Runnable::run, storage, state,
            "ENFORCE", (name, ip) -> {
                calls.incrementAndGet();
                return LookupResult.notPremium();
            }, budget);
        Recorder first = PasswordCommandTestSupport.player("FirstGuy", "203.0.113.1");
        Recorder second = PasswordCommandTestSupport.player("SecondGuy", "203.0.113.2");

        assertTrue(limited.onCommand(first.player(), null, "register", new String[]{"secret12", "secret12"}));
        assertTrue(limited.onCommand(second.player(), null, "register", new String[]{"secret12", "secret12"}));

        assertEquals(1, calls.get());
        assertFalse(storage.isRegistered("SecondGuy").get());
        assertTrue(second.said("Too many attempts"), second.transcript());
    }
}
