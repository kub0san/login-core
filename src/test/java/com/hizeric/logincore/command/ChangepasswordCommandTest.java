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

import java.nio.file.Path;
import java.time.Duration;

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
}
