package com.hizeric.logincore;

import com.hizeric.logincore.decision.LoginDecisionEngine;
import com.hizeric.logincore.mojang.LookupResult;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoginDecisionEngineTest {

    @Test
    void decisionInputHasExactlyNineComponents() {
        assertEquals(9, LoginDecisionEngine.DecisionInput.class.getRecordComponents().length);
    }

    @Test
    void rejectsInvalidNames() {
        LoginDecisionEngine.DecisionInput input = new LoginDecisionEngine.DecisionInput(
            "!bad!",
            false,
            null,
            false,
            null,
            null,
            false,
            false,
            null
        );

        assertEquals(LoginDecisionEngine.Decision.DISCONNECT_NAME_RESERVED, LoginDecisionEngine.decide(input));
    }

    @Test
    void unknownLookupWithoutLinkIsAlwaysKicked() {
        LoginDecisionEngine.DecisionInput input = new LoginDecisionEngine.DecisionInput(
            "Notch",
            true,
            LookupResult.unknown("timeout"),
            false,
            null,
            null,
            false,
            false,
            null
        );

        assertEquals(LoginDecisionEngine.Decision.KICK_VERIFY_FAILED, LoginDecisionEngine.decide(input));
    }

    @Test
    void storedPremiumStillRequiresHandshake() {
        LoginDecisionEngine.DecisionInput input = new LoginDecisionEngine.DecisionInput(
            "Notch",
            true,
            LookupResult.notPremium(),
            false,
            null,
            null,
            false,
            false,
            "PREMIUM"
        );

        LoginDecisionEngine.Decision decision = LoginDecisionEngine.decide(input);

        assertEquals(LoginDecisionEngine.Decision.HANDSHAKE_REQUIRED, decision);
        assertFalse(LoginDecisionEngine.shouldClassifyOffline(decision, input.lookupResult(), input.hasLink()));
    }

    @Test
    void blocksPremiumNameWithMismatchedClientUuidHint() {
        UUID premiumUuid = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1");
        UUID hintedUuid = UUID.fromString("11111111-1111-1111-1111-111111111111");

        LoginDecisionEngine.DecisionInput input = new LoginDecisionEngine.DecisionInput(
            "Notch",
            true,
            LookupResult.premium(premiumUuid, "Notch"),
            false,
            null,
            hintedUuid,
            false,
            false,
            null
        );

        assertEquals(LoginDecisionEngine.Decision.DISCONNECT_NAME_RESERVED, LoginDecisionEngine.decide(input));
    }

    @Test
    void requiresHandshakeForPremiumNames() {
        UUID premiumUuid = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1");

        LoginDecisionEngine.DecisionInput input = new LoginDecisionEngine.DecisionInput(
            "Notch",
            true,
            LookupResult.premium(premiumUuid, "Notch"),
            false,
            null,
            premiumUuid,
            false,
            false,
            null
        );

        assertEquals(LoginDecisionEngine.Decision.HANDSHAKE_REQUIRED, LoginDecisionEngine.decide(input));
    }

    @Test
    void rejectsAccountConflictAfterVerifiedSession() {
        assertEquals(
            LoginDecisionEngine.PostVerifyAction.ACCOUNT_CONFLICT,
            LoginDecisionEngine.decidePostVerify(
                true,
                UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1"),
                true,
                UUID.fromString("11111111-1111-1111-1111-111111111111"),
                LoginDecisionEngine.ExistingAccountPolicy.REQUIRE_PASSWORD_ONCE, null
            )
        );
    }

    @Test
    void sendsLinkedNamesThroughVerificationEvenIfLookupSaysNotPremium() {
        LoginDecisionEngine.DecisionInput input = new LoginDecisionEngine.DecisionInput(
            "Notch",
            true,
            LookupResult.notPremium(),
            true,
            UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1"),
            null,
            false,
            false,
            null
        );

        assertEquals(LoginDecisionEngine.Decision.HANDSHAKE_REQUIRED, LoginDecisionEngine.decide(input));
    }

    @Test
    void requiresPasswordOnceForExistingUnlinkedAccountsByDefault() {
        assertEquals(
            LoginDecisionEngine.PostVerifyAction.REQUIRE_PASSWORD_ONCE,
            LoginDecisionEngine.decidePostVerify(
                true,
                UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1"),
                true,
                null,
                LoginDecisionEngine.ExistingAccountPolicy.REQUIRE_PASSWORD_ONCE, null
            )
        );
    }

    @Test
    void rejectsVerifiedIdentityWhenStoredLinkUuidDiffers() {
        assertEquals(
            LoginDecisionEngine.PostVerifyAction.ACCOUNT_CONFLICT,
            LoginDecisionEngine.decidePostVerify(
                true,
                UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1"),
                true,
                UUID.fromString("11111111-1111-1111-1111-111111111111"),
                LoginDecisionEngine.ExistingAccountPolicy.REQUIRE_PASSWORD_ONCE, null
            )
        );
    }

    @Test
    void registersNewAuthMeAccountsAfterVerification() {
        assertEquals(
            LoginDecisionEngine.PostVerifyAction.REGISTER_AND_AUTO_LOGIN,
            LoginDecisionEngine.decidePostVerify(
                true,
                UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1"),
                false,
                null,
                LoginDecisionEngine.ExistingAccountPolicy.DENY, null
            )
        );
    }

    @Test
    void denyPolicyStillRejectsUnverifiedExistingAccounts() {
        assertEquals(
            LoginDecisionEngine.PostVerifyAction.DENY,
            LoginDecisionEngine.decidePostVerify(
                true,
                UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1"),
                true,
                null,
                LoginDecisionEngine.ExistingAccountPolicy.DENY, null
            )
        );
    }

    @Test
    void autoLogsInAccountsAlreadyLinkedToTheVerifiedUuid() {
        UUID uuid = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1");
        assertEquals(
            LoginDecisionEngine.PostVerifyAction.AUTO_LOGIN,
            LoginDecisionEngine.decidePostVerify(
                true,
                uuid,
                true,
                uuid,
                LoginDecisionEngine.ExistingAccountPolicy.DENY, null
            )
        );
    }

    @Test
    void rejectsFailedSessionVerification() {
        assertEquals(
            LoginDecisionEngine.PostVerifyAction.VERIFY_FAILED,
            LoginDecisionEngine.decidePostVerify(
                false,
                null,
                false,
                null,
                LoginDecisionEngine.ExistingAccountPolicy.REQUIRE_PASSWORD_ONCE, null
            )
        );
    }

    @Test
    void unknownLookupWithoutLinkIsDeniedByDefault() {
        LoginDecisionEngine.DecisionInput input = new LoginDecisionEngine.DecisionInput(
            "Notch",
            true,
            LookupResult.unknown("timeout"),
            false,
            null,
            null,
            false,
            false,
            null
        );

        assertEquals(LoginDecisionEngine.Decision.KICK_VERIFY_FAILED, LoginDecisionEngine.decide(input));
    }

    @Test
    void storedOfflinePremiumNameReachesHandshakeForMigration() {
        UUID premiumUuid = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1");
        LoginDecisionEngine.DecisionInput input = new LoginDecisionEngine.DecisionInput(
            "Notch", true, LookupResult.premium(premiumUuid, "Notch"),
            false, null, premiumUuid, false, false, "OFFLINE"
        );

        assertEquals(LoginDecisionEngine.Decision.HANDSHAKE_REQUIRED, LoginDecisionEngine.decide(input));
    }

    @Test
    void verifiedPremiumOnOfflineClassifiedNameSkipsPasswordGuard() {
        assertEquals(
            LoginDecisionEngine.PostVerifyAction.REGISTER_AND_AUTO_LOGIN,
            LoginDecisionEngine.decidePostVerify(
                true,
                UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1"),
                true,
                null,
                LoginDecisionEngine.ExistingAccountPolicy.REQUIRE_PASSWORD_ONCE,
                "OFFLINE"
            )
        );
    }

    @Test
    void storedPremiumIsNotDowngradedByUnknownLookup() {
        LoginDecisionEngine.DecisionInput input = new LoginDecisionEngine.DecisionInput(
            "Notch", true, LookupResult.unknown("timeout"),
            false, null, null, false, false, "PREMIUM"
        );

        LoginDecisionEngine.Decision decision = LoginDecisionEngine.decide(input);

        assertEquals(LoginDecisionEngine.Decision.HANDSHAKE_REQUIRED, decision);
        assertFalse(LoginDecisionEngine.shouldClassifyOffline(decision, input.lookupResult(), input.hasLink()));
    }

    @Test
    void storedPremiumNotFoundDoesNotFallThroughToPassword() {
        LoginDecisionEngine.DecisionInput input = new LoginDecisionEngine.DecisionInput(
            "Notch", true, LookupResult.notPremium(),
            false, null, null, false, false, "PREMIUM"
        );

        LoginDecisionEngine.Decision decision = LoginDecisionEngine.decide(input);

        assertEquals(LoginDecisionEngine.Decision.HANDSHAKE_REQUIRED, decision);
        assertFalse(LoginDecisionEngine.shouldClassifyOffline(decision, input.lookupResult(), input.hasLink()));
    }

    @Test
    void notFoundPassesThroughAndClassifiesOnlyWhenUnlinked() {
        LoginDecisionEngine.DecisionInput input = new LoginDecisionEngine.DecisionInput(
            "OfflineGuy", true, LookupResult.notPremium(),
            false, null, null, false, false, null
        );

        LoginDecisionEngine.Decision decision = LoginDecisionEngine.decide(input);

        assertEquals(LoginDecisionEngine.Decision.PASS_THROUGH, decision);
        assertTrue(LoginDecisionEngine.shouldClassifyOffline(decision, input.lookupResult(), input.hasLink()));
        assertFalse(LoginDecisionEngine.shouldClassifyOffline(decision,
            LookupResult.unknown("timeout"), input.hasLink()));
        assertFalse(LoginDecisionEngine.shouldClassifyOffline(decision,
            LookupResult.notPremium(), true));
    }

    @Test
    void unknownLookupNeverClassifiesOffline() {
        LoginDecisionEngine.DecisionInput denied = new LoginDecisionEngine.DecisionInput(
            "Notch", true, LookupResult.unknown("5xx"),
            false, null, null, false, false, null
        );
        LoginDecisionEngine.Decision deniedDecision = LoginDecisionEngine.decide(denied);
        assertEquals(LoginDecisionEngine.Decision.KICK_VERIFY_FAILED, deniedDecision);
        assertFalse(LoginDecisionEngine.shouldClassifyOffline(deniedDecision, denied.lookupResult(), false));
    }
}
