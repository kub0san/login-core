package com.hizeric.logincore.command;

import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.command.PasswordCommandTestSupport.Recorder;
import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.storage.Storage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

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
