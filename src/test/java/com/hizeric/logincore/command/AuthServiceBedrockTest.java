package com.hizeric.logincore.command;

import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.TestUuids;
import com.hizeric.logincore.auth.AuthService;
import com.hizeric.logincore.mojang.RateBudget;
import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.storage.Storage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Bedrock registration must skip the Mojang lookup (prefixed names can never classify there). */
class AuthServiceBedrockTest {

    @TempDir
    Path temporaryDirectory;

    private Storage storage;

    @BeforeEach
    void setUp() throws Exception {
        storage = new Storage(temporaryDirectory.resolve("auth-service-bedrock.db"));
    }

    @AfterEach
    void tearDown() {
        storage.close();
    }

    @Test
    void bedrockRegisterSkipsMojangLookupAndClassifiesOffline() {
        AuthState state = new AuthState();
        AtomicBoolean lookupCalled = new AtomicBoolean();
        AuthService service = new AuthService(TestPlugin.create(), Runnable::run, storage, state,
            candidate -> true, PasswordCommandTestSupport.permissiveBudget(), Runnable::run,
            new FailureTracker(), "ENFORCE",
            (name, ip) -> {
                lookupCalled.set(true);
                throw new AssertionError("Bedrock register must not call the Mojang lookup");
            }, true, uuid -> true);
        var recorder = PasswordCommandTestSupport.player(".Steve");

        service.submitRegister(recorder.player(), "secret12", "secret12");

        assertFalse(lookupCalled.get());
        assertTrue(state.isAuthenticated(TestUuids.of(".steve")), recorder.transcript());
        assertTrue(recorder.said("registered"), recorder.transcript());
    }
}
