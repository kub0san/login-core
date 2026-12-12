package com.hizeric.logincore.command;

import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.TestUuids;
import com.hizeric.logincore.command.PasswordCommandTestSupport.Recorder;
import com.hizeric.logincore.mojang.LookupResult;
import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.storage.Storage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;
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
}
