package com.hizeric.logincore.command;

import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.TestUuids;
import com.hizeric.logincore.command.PasswordCommandTestSupport.Recorder;
import com.hizeric.logincore.mojang.LookupResult;
import com.hizeric.logincore.mojang.RateBudget;
import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.storage.Storage;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClaimCommandTest {

    @TempDir
    Path temporaryDirectory;

    private Storage storage;
    private ClaimCommand command;

    @BeforeEach
    void setUp() throws Exception {
        storage = new Storage(temporaryDirectory.resolve("claim.db"));
        storage.registerPlayer("OldGuy", "secret12").get();
        command = new ClaimCommand(TestPlugin.create(), Runnable::run, storage, new AuthState(),
            PasswordCommandTestSupport.permissiveBudget(), Runnable::run);
    }

    @AfterEach
    void tearDown() {
        storage.close();
    }

    private ClaimCommand claimWithLookup(String mode, BiFunction<String, String, LookupResult> lookup) {
        return new ClaimCommand(TestPlugin.create(), Runnable::run, storage, new AuthState(),
            PasswordCommandTestSupport.permissiveBudget(), Runnable::run, new FailureTracker(), mode, lookup);
    }

    private void assertClaimRefused(Recorder player) throws Exception {
        assertEquals(1, player.messages().size(), player.transcript());
        assertEquals("Claim failed. Check the old name and password.", player.messages().get(0),
            "lookup refusals use the generic claim message and must not leak premium existence");
        assertTrue(player.kicks().isEmpty(), player.kicks().toString());
        assertTrue(storage.isRegistered("OldGuy").get(), "a refused claim must not transfer the account");
        assertFalse(storage.isRegistered("NewGuy").get(), "a refused claim must not register the current name");
    }

    private void assertClaimTransferred(Recorder player) throws Exception {
        assertEquals(1, player.kicks().size(), player.transcript());
        assertTrue(player.kicks().get(0).contains("Identity claimed"), player.kicks().toString());
        assertFalse(storage.isRegistered("OldGuy").get());
        assertTrue(storage.isRegistered("NewGuy").get());
    }

    @Test
    void wrongPasswordAndUnknownAccountShareOneGenericMessage() {
        Recorder wrong = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");
        assertTrue(command.onCommand(wrong.player(), null, "claim",
            new String[]{"OldGuy", "wrongpass"}));

        Recorder unknown = PasswordCommandTestSupport.player("NewGuy", "203.0.113.2");
        assertTrue(command.onCommand(unknown.player(), null, "claim",
            new String[]{"NoSuchGuy", "wrongpass"}));

        assertEquals(1, wrong.messages().size(), wrong.transcript());
        assertEquals(1, unknown.messages().size(), unknown.transcript());
        assertEquals("Claim failed. Check the old name and password.", wrong.messages().get(0));
        assertEquals(wrong.messages().get(0), unknown.messages().get(0),
            "the reply must not reveal whether the old account exists");
    }

    @Test
    void storedPremiumOldNameSharesTheGenericClaimMessage() throws Exception {
        // #32: the stored-PREMIUM refusal is pre-proof, so it must not read differently
        // from a wrong password or an unknown account.
        storage.setClassification("PremiumGuy", "PREMIUM").get();
        storage.registerPlayer("PremiumGuy", "secret12").get();
        Recorder player = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");

        assertTrue(command.onCommand(player.player(), null, "claim",
            new String[]{"PremiumGuy", "secret12"}));

        assertEquals(1, player.messages().size(), player.transcript());
        assertEquals("Claim failed. Check the old name and password.", player.messages().get(0),
            player.transcript());
        assertFalse(player.transcript().toLowerCase().contains("premium"), player.transcript());
        assertTrue(storage.isRegistered("PremiumGuy").get(), "a refused claim must not transfer the account");
        assertFalse(storage.isRegistered("NewGuy").get());
    }

    @Test
    void premiumClaimAttemptsCountTowardLockout() throws Exception {
        // #32 round 1: a stored-PREMIUM old-name claim records a failure on the shared
        // tracker (after its dummy verify), so five probes lock the name; the sixth
        // fast-refuses with the same generic message and never reaches BCrypt.
        AtomicInteger bcryptTasks = new AtomicInteger();
        java.util.concurrent.Executor countingWorkers = task -> {
            bcryptTasks.incrementAndGet();
            task.run();
        };
        FailureTracker sharedFailures = new FailureTracker();
        try (Storage countingStorage = new Storage(
                temporaryDirectory.resolve("claim-premium-dummy.db"),
                java.time.Duration.ofDays(7), countingWorkers)) {
            countingStorage.setClassification("PremiumGuy", "PREMIUM").get();
            countingStorage.registerPlayer("PremiumGuy", "secret12").get();
            bcryptTasks.set(0);
            ClaimCommand premiumClaim = new ClaimCommand(TestPlugin.create(), Runnable::run,
                countingStorage, new AuthState(), PasswordCommandTestSupport.permissiveBudget(),
                Runnable::run, sharedFailures, "ENFORCE",
                (name, ip) -> LookupResult.notPremium());
            Recorder player = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");
            for (int attempt = 0; attempt < 5; attempt++) {
                assertTrue(premiumClaim.onCommand(player.player(), null, "claim",
                    new String[]{"PremiumGuy", "secret12"}));
            }
            assertTrue(sharedFailures.isLocked("premiumguy"),
                "five premium claim probes must exhaust the shared failure budget");
            assertEquals(5, bcryptTasks.get(),
                "each unlocked premium claim probe must run one dummy verify");

            Recorder freshIp = PasswordCommandTestSupport.player("NewGuy", "198.51.100.7");
            assertTrue(premiumClaim.onCommand(freshIp.player(), null, "claim",
                new String[]{"PremiumGuy", "secret12"}));
            assertEquals(5, bcryptTasks.get(),
                "the locked sixth probe must fast-refuse without reaching BCrypt");
            assertEquals(1, freshIp.messages().size(), freshIp.transcript());
            assertEquals("Claim failed. Check the old name and password.", freshIp.messages().get(0),
                "the locked premium claim keeps the generic claim message");
            assertTrue(countingStorage.isRegistered("PremiumGuy").get(), "a refused claim must not transfer");
            assertFalse(countingStorage.isRegistered("NewGuy").get());
        }
    }

    @Test
    void sixthAttemptFromFreshIpIsRefusedEvenWithTheCorrectPassword() throws Exception {
        Recorder player = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");
        for (int attempt = 0; attempt < 5; attempt++) {
            assertTrue(command.onCommand(player.player(), null, "claim",
                new String[]{"OldGuy", "wrongpass"}));
        }
        assertTrue(player.messages().stream()
            .allMatch(message -> message.equals("Claim failed. Check the old name and password.")),
            player.transcript());

        Recorder freshIp = PasswordCommandTestSupport.player("NewGuy", "198.51.100.7");
        assertTrue(command.onCommand(freshIp.player(), null, "claim",
            new String[]{"OldGuy", "secret12"}));

        assertEquals(1, freshIp.messages().size(), freshIp.transcript());
        assertEquals("Claim failed. Check the old name and password.", freshIp.messages().get(0));
        assertTrue(freshIp.kicks().isEmpty(), freshIp.kicks().toString());
        assertTrue(storage.isRegistered("OldGuy").get(), "the locked-out claim must not transfer");
        assertFalse(storage.isRegistered("NewGuy").get());
    }

    // Issue #15: /claim must gate the CURRENT name by mode, like /register gates its name.
    // The old-name PREMIUM check and local storage state alone let a primed OFFLINE squat
    // transfer onto a premium name.

    @Test
    void enforceClaimOntoConfirmedPremiumCurrentNameIsRefused() throws Exception {
        ClaimCommand gated = claimWithLookup("ENFORCE",
            (name, ip) -> LookupResult.premium(UUID.randomUUID(), "NewGuy"));
        Recorder player = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");

        assertTrue(gated.onCommand(player.player(), null, "claim", new String[]{"OldGuy", "secret12"}));

        assertClaimRefused(player);
    }

    @Test
    void enforceClaimOntoUnknownCurrentNameIsRefused() throws Exception {
        ClaimCommand gated = claimWithLookup("ENFORCE", (name, ip) -> LookupResult.unknown("timeout"));
        Recorder player = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");

        assertTrue(gated.onCommand(player.player(), null, "claim", new String[]{"OldGuy", "secret12"}));

        assertClaimRefused(player);
    }

    @Test
    void enforceClaimOntoConfirmedNotPremiumCurrentNameSucceeds() throws Exception {
        ClaimCommand gated = claimWithLookup("ENFORCE", (name, ip) -> LookupResult.notPremium());
        Recorder player = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");

        assertTrue(gated.onCommand(player.player(), null, "claim", new String[]{"OldGuy", "secret12"}));

        assertClaimTransferred(player);
    }

    @Test
    void committedClaimEscapesMiniMessageTagsInCurrentName() {
        Recorder player = PasswordCommandTestSupport.player("<red>Evil", "203.0.113.1");

        assertTrue(command.onCommand(player.player(), null, "claim", new String[]{"OldGuy", "secret12"}));

        assertTrue(player.messages().stream().anyMatch(m -> m.contains("Account moved to <red>Evil.")),
            player.transcript());
    }

    @Test
    void shadowClaimOntoConfirmedPremiumCurrentNameIsRefused() throws Exception {
        ClaimCommand gated = claimWithLookup("SHADOW",
            (name, ip) -> LookupResult.premium(UUID.randomUUID(), "NewGuy"));
        Recorder player = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");

        assertTrue(gated.onCommand(player.player(), null, "claim", new String[]{"OldGuy", "secret12"}));

        assertClaimRefused(player);
    }

    @Test
    void shadowClaimOntoUnknownCurrentNameSucceeds() throws Exception {
        // SHADOW never blocks on uncertainty: only a confirmed PREMIUM current name is refused.
        ClaimCommand gated = claimWithLookup("SHADOW", (name, ip) -> LookupResult.unknown("timeout"));
        Recorder player = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");

        assertTrue(gated.onCommand(player.player(), null, "claim", new String[]{"OldGuy", "secret12"}));

        assertClaimTransferred(player);
    }

    @Test
    void shadowClaimOntoConfirmedNotPremiumCurrentNameSucceeds() throws Exception {
        ClaimCommand gated = claimWithLookup("SHADOW", (name, ip) -> LookupResult.notPremium());
        Recorder player = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");

        assertTrue(gated.onCommand(player.player(), null, "claim", new String[]{"OldGuy", "secret12"}));

        assertClaimTransferred(player);
    }

    @Test
    void lockedOutClaimDoesNotBurnLookupBudget() throws Exception {
        // Ordering: the lockout check (and password proof) run before the Mojang lookup, so a
        // locked-out or wrong-password attempt never spends lookup budget on the current name.
        AtomicInteger lookups = new AtomicInteger();
        ClaimCommand gated = claimWithLookup("ENFORCE", (name, ip) -> {
            lookups.incrementAndGet();
            return LookupResult.notPremium();
        });
        Recorder player = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");
        for (int attempt = 0; attempt < 5; attempt++) {
            gated.onCommand(player.player(), null, "claim", new String[]{"OldGuy", "wrongpass"});
        }
        assertEquals(0, lookups.get(), "wrong-password attempts must not reach the name lookup");

        Recorder freshIp = PasswordCommandTestSupport.player("NewGuy", "198.51.100.7");
        assertTrue(gated.onCommand(freshIp.player(), null, "claim", new String[]{"OldGuy", "secret12"}));
        assertEquals(0, lookups.get(), "a locked-out claim must not reach the name lookup");
        assertClaimRefused(freshIp);
    }

    @Test
    void invalidClaimTargetNamesAreRefusedGenericallyBeforeAnyVerifyOrLookup() throws Exception {
        // #37: InputSanitizer.validName gates the claim target (same helper as admin
        // commands); invalid targets get the generic CLAIM_FAILED reply and must burn
        // neither a BCrypt verify nor a Mojang lookup.
        AtomicInteger bcryptTasks = new AtomicInteger();
        java.util.concurrent.Executor countingWorkers = task -> {
            bcryptTasks.incrementAndGet();
            task.run();
        };
        AtomicInteger lookups = new AtomicInteger();
        try (Storage countingStorage = new Storage(
                temporaryDirectory.resolve("claim-validname.db"),
                java.time.Duration.ofDays(7), countingWorkers)) {
            countingStorage.registerPlayer("OldGuy", "secret12").get();
            bcryptTasks.set(0);
            ClaimCommand gated = new ClaimCommand(TestPlugin.create(), Runnable::run, countingStorage,
                new AuthState(), PasswordCommandTestSupport.permissiveBudget(), Runnable::run,
                new FailureTracker(), "ENFORCE", (name, ip) -> {
                    lookups.incrementAndGet();
                    return LookupResult.notPremium();
                });
            String[] invalidTargets = {"bad\nname", "x".repeat(17), "", "bad-name", "bad name"};
            for (String target : invalidTargets) {
                Recorder player = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");
                assertTrue(gated.onCommand(player.player(), null, "claim",
                    new String[]{target, "secret12"}));
                assertEquals(1, player.messages().size(),
                    "target [" + target.replace("\n", "\\n") + "] transcript: " + player.transcript());
                assertEquals("Claim failed. Check the old name and password.", player.messages().get(0),
                    "target [" + target.replace("\n", "\\n") + "] must get the generic claim refusal");
                assertTrue(player.kicks().isEmpty(), player.kicks().toString());
            }
            assertEquals(0, lookups.get(), "invalid targets must not reach the Mojang lookup");
            assertEquals(0, bcryptTasks.get(), "invalid targets must not reach BCrypt verification");
            assertTrue(countingStorage.isRegistered("OldGuy").get());
            assertFalse(countingStorage.isRegistered("NewGuy").get());
        }
    }

    @Test
    void alreadyLoggedInRefusalTellsPlayerToLogoutFirst() {
        // #37: the old copy ("Run /claim before logging in…") instructed an already
        // logged-in player to do something impossible; guidance must be logout-first.
        AuthState authenticated = new AuthState();
        authenticated.authenticate(TestUuids.of("NewGuy"));
        ClaimCommand gated = new ClaimCommand(TestPlugin.create(), Runnable::run, storage, authenticated,
            PasswordCommandTestSupport.permissiveBudget(), Runnable::run);
        Recorder player = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");

        assertTrue(gated.onCommand(player.player(), null, "claim", new String[]{"OldGuy", "secret12"}));

        assertEquals(1, player.messages().size(), player.transcript());
        assertTrue(player.messages().get(0).contains("/logout"), player.transcript());
        assertFalse(player.transcript().contains("before logging in"), player.transcript());
    }

    @Test
    void correctPasswordTransfersAfterFailuresBelowTheLimit() throws Exception {
        Recorder player = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");
        for (int attempt = 0; attempt < 4; attempt++) {
            command.onCommand(player.player(), null, "claim",
                new String[]{"OldGuy", "wrongpass"});
        }

        assertTrue(command.onCommand(player.player(), null, "claim",
            new String[]{"OldGuy", "secret12"}));

        assertEquals(1, player.kicks().size(), player.transcript());
        assertTrue(player.kicks().get(0).contains("Identity claimed"), player.kicks().toString());
        assertFalse(storage.isRegistered("OldGuy").get());
        assertTrue(storage.isRegistered("NewGuy").get());
    }

    // Guard branches (issue #33): sender type, arity, control chars, budget, rejection,
    // same-name, conflict, in-flight dedupe, tab completion.

    @Test
    void nonPlayerSenderIsRefused() {
        List<String> messages = new ArrayList<>();
        CommandSender console = (CommandSender) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{CommandSender.class}, (self, method, args) -> {
                if (method.getName().equals("sendMessage") && args[args.length - 1] instanceof Component c) {
                    messages.add(PlainTextComponentSerializer.plainText().serialize(c));
                }
                return method.getReturnType() == boolean.class ? Boolean.FALSE : null;
            });

        assertTrue(command.onCommand(console, null, "claim", new String[]{"OldGuy", "secret12"}));

        assertEquals(List.of("Players only."), messages);
    }

    @Test
    void wrongArgumentCountsShowUsageAndClearInFlight() throws Exception {
        Recorder player = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");
        for (String[] args : new String[][]{{}, {"OldGuy"}, {"OldGuy", "secret12", "extra"}}) {
            assertTrue(command.onCommand(player.player(), null, "claim", args));
        }
        assertEquals(3, player.messages().size(), player.transcript());
        assertTrue(player.messages().stream().allMatch(m -> m.equals("Usage: /claim <old-username> <password>")),
            player.transcript());
        assertTrue(storage.isRegistered("OldGuy").get(), "usage refusals must not transfer");

        // inFlight must have been cleared on the usage path, so a well-formed claim still works.
        assertTrue(command.onCommand(player.player(), null, "claim", new String[]{"OldGuy", "secret12"}));
        assertTrue(storage.isRegistered("NewGuy").get(), "well-formed claim after usage refusals must transfer");
    }

    @Test
    void controlCharacterInPasswordIsInvalidInputAndClearsInFlight() throws Exception {
        Recorder player = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");

        assertTrue(command.onCommand(player.player(), null, "claim", new String[]{"OldGuy", "sec\nret12"}));

        assertEquals(List.of("Invalid input."), player.messages(), player.transcript());
        assertTrue(storage.isRegistered("OldGuy").get());

        assertTrue(command.onCommand(player.player(), null, "claim", new String[]{"OldGuy", "secret12"}));
        assertTrue(storage.isRegistered("NewGuy").get());
    }

    @Test
    void exhaustedRateBudgetRefusesBeforeAnyVerify() throws Exception {
        ClaimCommand throttled = new ClaimCommand(TestPlugin.create(), Runnable::run, storage, new AuthState(),
            new RateBudget(1, Duration.ofMinutes(10), 100, Duration.ofMinutes(1)), Runnable::run);
        Recorder first = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");
        assertTrue(throttled.onCommand(first.player(), null, "claim", new String[]{"OldGuy", "wrongpass"}));

        Recorder second = PasswordCommandTestSupport.player("NewGuy", "203.0.113.2");
        assertTrue(throttled.onCommand(second.player(), null, "claim", new String[]{"OldGuy", "secret12"}));

        assertEquals(List.of("Too many attempts. Please wait a moment."), second.messages(), second.transcript());
        assertTrue(second.kicks().isEmpty(), second.kicks().toString());
        assertTrue(storage.isRegistered("OldGuy").get(), "a throttled claim must not transfer even with the right password");
        assertFalse(storage.isRegistered("NewGuy").get());
    }

    @Test
    void rejectedWorkerExecutionSaysServerBusyAndClearsInFlight() throws Exception {
        ClaimCommand rejecting = new ClaimCommand(TestPlugin.create(),
            task -> { throw new RejectedExecutionException("pool saturated"); },
            storage, new AuthState(), PasswordCommandTestSupport.permissiveBudget(), Runnable::run);
        Recorder player = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");

        assertTrue(rejecting.onCommand(player.player(), null, "claim", new String[]{"OldGuy", "secret12"}));

        assertEquals(List.of("Server is busy. Please try again."), player.messages(), player.transcript());
        assertTrue(storage.isRegistered("OldGuy").get());

        assertTrue(command.onCommand(player.player(), null, "claim", new String[]{"OldGuy", "secret12"}));
        assertTrue(storage.isRegistered("NewGuy").get(), "inFlight must be cleared after a rejected submission");
    }

    @Test
    void claimingOwnCurrentNameIsRefused() throws Exception {
        Recorder player = PasswordCommandTestSupport.player("OldGuy", "203.0.113.1");

        assertTrue(command.onCommand(player.player(), null, "claim", new String[]{"oldguy", "secret12"}));

        assertEquals(List.of("Your current name is already that account's name."), player.messages(), player.transcript());
        assertTrue(player.kicks().isEmpty(), player.kicks().toString());
        assertTrue(storage.isRegistered("OldGuy").get());
    }

    @Test
    void alreadyRegisteredCurrentNameReportsConflictAndKeepsBothAccounts() throws Exception {
        storage.registerPlayer("NewGuy", "otherpass12").get();
        Recorder player = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");

        assertTrue(command.onCommand(player.player(), null, "claim", new String[]{"OldGuy", "secret12"}));

        assertEquals(1, player.messages().size(), player.transcript());
        assertTrue(player.messages().get(0).contains("already taken"), player.transcript());
        assertTrue(storage.isRegistered("OldGuy").get(), "a conflicting claim must not delete the old account");
        assertTrue(storage.isRegistered("NewGuy").get());
    }

    @Test
    void secondClaimWhileFirstIsInFlightIsRefusedThenFirstCompletes() throws Exception {
        List<Runnable> queued = new ArrayList<>();
        ClaimCommand queuedCommand = new ClaimCommand(TestPlugin.create(), queued::add, storage, new AuthState(),
            PasswordCommandTestSupport.permissiveBudget(), Runnable::run);
        Recorder player = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");

        assertTrue(queuedCommand.onCommand(player.player(), null, "claim", new String[]{"OldGuy", "secret12"}));
        assertEquals(1, queued.size(), "the first claim must be queued on the worker");

        assertTrue(queuedCommand.onCommand(player.player(), null, "claim", new String[]{"OldGuy", "secret12"}));
        assertEquals(List.of("Claim already in progress."), player.messages(), player.transcript());
        assertEquals(1, queued.size(), "the duplicate claim must not queue a second worker task");

        queued.get(0).run();
        assertTrue(storage.isRegistered("NewGuy").get(), "the original claim must transfer once its task runs");
        assertTrue(player.kicks().stream().anyMatch(k -> k.contains("Identity claimed")), player.kicks().toString());
    }

    @Test
    void tabCompletionSuggestsNothing() {
        Recorder player = PasswordCommandTestSupport.player("NewGuy", "203.0.113.1");
        assertTrue(command.onTabComplete(player.player(), null, "claim", new String[]{""}).isEmpty());
        assertTrue(command.onTabComplete(player.player(), null, "claim", new String[]{"OldGuy", ""}).isEmpty());
    }
}
