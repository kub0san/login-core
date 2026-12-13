package com.hizeric.logincore.auth;

import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.TestUuids;
import com.hizeric.logincore.decision.LoginDecisionEngine;
import com.hizeric.logincore.events.LoginEvent;
import com.hizeric.logincore.events.RegisterEvent;
import com.hizeric.logincore.mojang.MojangClient;
import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.session.VerifiedSessions;
import com.hizeric.logincore.session.VerifiedSessions.VerifiedSession;
import com.hizeric.logincore.storage.Storage;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.BanList;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import io.papermc.paper.connection.PlayerConfigurationConnection;
import io.papermc.paper.connection.PlayerConnection;
import io.papermc.paper.connection.PlayerLoginConnection;
import io.papermc.paper.event.connection.PlayerConnectionValidateLoginEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockbukkit.mockbukkit.MockBukkit;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommitBeforeGrantTest {

    private static final String UUID_TEXT = "069a79f4-44e9-4726-a5be-fca90e38a0e1";

    @TempDir
    Path temporaryDirectory;

    @Test
    void failedPersistenceRejectsAndDoesNotGrant() throws Exception {
        Storage storage = new Storage(temporaryDirectory.resolve("closed.db"));
        storage.close();
        VerifiedSessions sessions = new VerifiedSessions();
        sessions.put(session());
        List<String> grants = new ArrayList<>();
        LoginListener listener = listener(storage, sessions, grants);
        AsyncPlayerPreLoginEvent event = event();

        listener.onAsyncPreLogin(event);

        assertTrue(grants.isEmpty(), "a failed write must not grant");
        assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, event.getLoginResult());
        assertTrue(sessions.find("Notch", event.getAddress()).isEmpty(), "session must be one-shot");
    }

    @Test
    void classificationConflictRejectsAndDoesNotGrant() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("conflict.db"))) {
            // Accounted OFFLINE (account row + classification): write-once conflict stays (#14
            // replaces only classification-only squats, which have no account behind them).
            assertTrue(storage.registerOffline("Notch", "secret12").get());
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session());
            List<String> grants = new ArrayList<>();
            LoginListener listener = listener(storage, sessions, grants);
            AsyncPlayerPreLoginEvent event = event();

            listener.onAsyncPreLogin(event);

            assertTrue(grants.isEmpty());
            assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, event.getLoginResult());
            assertTrue(storage.link("Notch").get().isEmpty(), "no link may be written after a CAS conflict");
            assertEquals("OFFLINE", storage.classification("Notch").get().orElseThrow());
        }
    }

    @Test
    void autoLoginStillCommitsBeforeGrant() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("success.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session());
            AtomicBoolean committedBeforeGrant = new AtomicBoolean(false);
            List<String> released = new ArrayList<>();
            List<String> grants = new ArrayList<>();
            LoginListener listener = listener(storage, sessions, released::add, name -> {
                grants.add(name);
                committedBeforeGrant.set("PREMIUM".equals(storage.classification("Notch").join().orElse(null))
                    && storage.link("Notch").join().isPresent());
            });
            AsyncPlayerPreLoginEvent event = event();

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult());
            assertEquals(List.of("Notch"), grants);
            assertEquals(List.of("connection"), released);
            assertTrue(committedBeforeGrant.get(), "grant must observe both committed writes");
            assertTrue(sessions.consume("Notch", event.getAddress()).isEmpty(), "a second hook cannot reuse it");
        }
    }

    @Test
    void failedLinkWriteRollsBackClassificationAndDoesNotGrant() throws Exception {
        String otherUuid = "00000000-0000-0000-0000-000000000002";
        try (Storage storage = new Storage(temporaryDirectory.resolve("rollback.db"))) {
            // Same name, different UUID: a genuine conflict, not a premium rename.
            storage.putLink("Notch", otherUuid, "Notch", "AUTO").get();
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session());
            List<String> grants = new ArrayList<>();
            LoginListener listener = listener(storage, sessions, grants);
            AsyncPlayerPreLoginEvent event = event();

            listener.onAsyncPreLogin(event);

            assertTrue(grants.isEmpty());
            assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, event.getLoginResult());
            assertTrue(storage.classification("Notch").get().isEmpty(),
                "a failed link insert must not leave a permanent PREMIUM classification behind");
        }
    }

    @Test
    void uuidConflictRejectsAndDoesNotGrant() throws Exception {
        String otherUuid = "00000000-0000-0000-0000-000000000001";
        try (Storage storage = new Storage(temporaryDirectory.resolve("uuid-conflict.db"))) {
            storage.putLink("Notch", otherUuid, "Notch", "AUTO").get();
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session());
            List<String> grants = new ArrayList<>();
            LoginListener listener = listener(storage, sessions, grants);
            AsyncPlayerPreLoginEvent event = event();

            listener.onAsyncPreLogin(event);

            assertTrue(grants.isEmpty());
            assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, event.getLoginResult());
            assertEquals(otherUuid, storage.link("Notch").get().orElseThrow().mojangUuid(),
                "the conflicting UUID must not be overwritten");
            assertTrue(storage.classification("Notch").get().isEmpty(),
                "a UUID conflict must not leave a PREMIUM classification behind");
        }
    }

    @Test
    void renamedPremiumMigratesAndGrants() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("rename-migration.db"))) {
            storage.putLink("Old", UUID_TEXT, "Old", "AUTO").get();
            // Drive the session through the real decision: the squatted name is registered and
            // OFFLINE-classified, so the premium must arrive as REGISTER_AND_AUTO_LOGIN.
            LoginDecisionEngine.PostVerifyAction action = LoginDecisionEngine.decidePostVerify(
                true, UUID.fromString(UUID_TEXT), true, null,
                LoginDecisionEngine.ExistingAccountPolicy.REQUIRE_PASSWORD_ONCE, "OFFLINE");
            assertEquals(LoginDecisionEngine.PostVerifyAction.REGISTER_AND_AUTO_LOGIN, action);
            boolean shouldRegister = action == LoginDecisionEngine.PostVerifyAction.REGISTER_AND_AUTO_LOGIN;
            boolean requirePasswordOnce = action == LoginDecisionEngine.PostVerifyAction.REQUIRE_PASSWORD_ONCE;
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(new VerifiedSession(
                "connection", "new", "127.0.0.1",
                MojangClient.SessionResult.verified(UUID.fromString(UUID_TEXT), "new"),
                Optional.empty(), true, shouldRegister, requirePasswordOnce, !requirePasswordOnce,
                requirePasswordOnce ? "PASSWORD_ONCE" : "AUTO"));
            List<String> grants = new ArrayList<>();
            LoginListener listener = listener(storage, sessions, grants);
            AsyncPlayerPreLoginEvent event = event("new");

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult(),
                "a migrated premium must not be kicked as an already-existing account");
            assertEquals(List.of("new"), grants, "a migrated rename follows the normal grant path");
            assertTrue(storage.link("old").get().isEmpty(), "the old link must be released");
            assertEquals(UUID_TEXT, storage.link("new").get().orElseThrow().mojangUuid());
            assertEquals("new", storage.link("new").get().orElseThrow().name());
            assertEquals(1, storage.summary().get().links(), "exactly one link survives the migration");
            assertTrue(storage.authmeToken("new").get().orElseThrow().length() == 36,
                "the migration must write the stable account token for the cookie");
        }
    }

    @Test
    void onlineSquatterIsKickedAndInflightAuthCancelledOnRename() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("online-squatter.db"))) {
            storage.putLink("Old", UUID_TEXT, "Old", "AUTO").get();
            InetSocketAddress squatterAddress = new InetSocketAddress("10.0.0.2", 25565);
            VerifiedSession squatterSession = new VerifiedSession(
                "squatter-connection", "new", "10.0.0.2",
                MojangClient.SessionResult.verified(UUID.randomUUID(), "new"),
                Optional.empty(), false, false, false, true, "AUTO");
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(squatterSession);
            sessions.put(session("new"));
            List<String> kicks = new ArrayList<>();
            Player squatter = player("new", squatterAddress, kicks, TestUuids.of("squatter-new"));
            List<String> grants = new ArrayList<>();
            LoginListener listener = listener(storage, sessions, grants);
            listener.onlinePlayerLookup = name -> name.equalsIgnoreCase("new") ? squatter : null;
            java.util.Map<String, String> pending = pendingRegistrations(listener);
            pending.put("new@10.0.0.2@" + TestUuids.of("squatter-new"), "squatter-token");
            AsyncPlayerPreLoginEvent event = event("new");

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult());
            assertEquals(List.of("new"), grants);
            assertEquals(1, kicks.size(), kicks.toString());
            assertTrue(kicks.get(0).contains("account-conflict"), kicks.toString());
            assertTrue(pending.isEmpty(), "the squatter's pending registration must be cancelled");
            assertTrue(sessions.find("new", squatterAddress).isEmpty(),
                "the squatter's in-flight verified session must be dropped");
            assertTrue(storage.link("old").get().isEmpty());
            assertEquals(UUID_TEXT, storage.link("new").get().orElseThrow().mojangUuid());
        }
    }

    @Test
    void squatterLookupFailureDoesNotBlockRename() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("squatter-lookup-fail.db"))) {
            storage.putLink("Old", UUID_TEXT, "Old", "AUTO").get();
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session("new"));
            List<String> grants = new ArrayList<>();
            LoginListener listener = listener(storage, sessions, grants);
            listener.onlinePlayerLookup = name -> {
                throw new IllegalStateException("no live server");
            };
            AsyncPlayerPreLoginEvent event = event("new");

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult());
            assertEquals(List.of("new"), grants);
            assertEquals(UUID_TEXT, storage.link("new").get().orElseThrow().mojangUuid());
        }
    }

    @Test
    void squatterLookupRunsOnlyInsideTheMainThreadSeam() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("squatter-seam.db"))) {
            storage.putLink("Old", UUID_TEXT, "Old", "AUTO").get();
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session("new"));
            List<String> kicks = new ArrayList<>();
            Player squatter = player("new", new InetSocketAddress("10.0.0.2", 25565), kicks, TestUuids.of("squatter-new"));
            List<Runnable> queued = new ArrayList<>();
            List<String> grants = new ArrayList<>();
            LoginListener listener = new LoginListener(plugin(), new AuthState(), storage, sessions,
                ignored -> { }, grants::add, name -> true, (name, password) -> true,
                (name, address) -> false, queued::add);
            java.util.concurrent.atomic.AtomicInteger lookups = new java.util.concurrent.atomic.AtomicInteger();
            listener.onlinePlayerLookup = name -> {
                lookups.incrementAndGet();
                return squatter;
            };
            AsyncPlayerPreLoginEvent event = event("new");

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult());
            assertEquals(0, lookups.get(),
                "the async pre-login path must not touch the Bukkit player lookup");
            assertTrue(kicks.isEmpty(), "no kick before the main-thread seam runs");

            queued.forEach(Runnable::run);

            assertEquals(1, lookups.get(), "the lookup runs exactly once, inside onMain");
            assertEquals(1, kicks.size(), kicks.toString());
        }
    }

    @Test
    void passwordOnceRenameDoesNotEvictThePremiumCaller() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("password-once-rename-caller.db"))) {
            storage.putLink("Old", UUID_TEXT, "Old", "AUTO").get();
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(passwordOnceRenameSession());
            AuthState authState = new AuthState();
            List<Runnable> queued = new ArrayList<>();
            List<String> released = new ArrayList<>();
            LoginListener listener = new LoginListener(plugin(), authState, storage, sessions,
                released::add, ignored -> { }, name -> true, (name, password) -> true,
                (name, address) -> false, queued::add);
            // Caller UUID is the stable/offline UUID of the joining connection, NOT the Mojang
            // premium UUID (use-premium-uuid:false), so exclusion must compare to the caller.
            UUID callerUuid = TestUuids.of("new");
            List<String> callerKicks = new ArrayList<>();
            Player caller = player("new", new InetSocketAddress("127.0.0.1", 25565), callerKicks, callerUuid);
            listener.onlinePlayerLookup = name -> name.equalsIgnoreCase("new") ? caller : null;

            listener.onAsyncPreLogin(event("new"));
            authState.authenticate(callerUuid);
            assertTrue(listener.onPasswordLogin(caller), "the premium caller must be released");

            for (int i = 0; i < queued.size(); i++) {
                queued.get(i).run();
                assertTrue(callerKicks.isEmpty(),
                    "the caller is the online player and must never be evicted: " + callerKicks);
                assertTrue(authState.isAuthenticated(callerUuid), "the caller must never be logged out");
            }
            assertTrue(TestPlugin.firedEvents().stream()
                .anyMatch(fired -> fired instanceof LoginEvent login && login.getPlayer() == caller),
                "authentication must proceed to LoginEvent");
            assertEquals(List.of("connection"), released);
            assertTrue(storage.link("old").get().isEmpty());
            assertEquals(UUID_TEXT, storage.link("new").get().orElseThrow().mojangUuid());
        }
    }

    @Test
    void passwordOnceRenameEvictsDistinctSquatterAndLogsOutBeforeKick() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("password-once-rename-squatter.db"))) {
            storage.putLink("Old", UUID_TEXT, "Old", "AUTO").get();
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(passwordOnceRenameSession());
            AuthState authState = new AuthState();
            List<Runnable> queued = new ArrayList<>();
            List<String> released = new ArrayList<>();
            LoginListener listener = new LoginListener(plugin(), authState, storage, sessions,
                released::add, ignored -> { }, name -> true, (name, password) -> true,
                (name, address) -> false, queued::add);
            UUID callerUuid = TestUuids.of("new");
            UUID squatterUuid = TestUuids.of("squatter-new");
            List<String> callerKicks = new ArrayList<>();
            List<String> squatterKicks = new ArrayList<>();
            Player caller = player("new", new InetSocketAddress("127.0.0.1", 25565), callerKicks, callerUuid);
            Player squatter = player("new", new InetSocketAddress("10.0.0.2", 25565), squatterKicks,
                squatterUuid, () -> authState.isAuthenticated(squatterUuid));
            listener.onlinePlayerLookup = name -> name.equalsIgnoreCase("new") ? squatter : null;
            authState.authenticate(squatterUuid);

            listener.onAsyncPreLogin(event("new"));
            assertTrue(listener.onPasswordLogin(caller), "the caller must proceed after evicting the squatter");
            for (int i = 0; i < queued.size(); i++) {
                queued.get(i).run();
            }

            assertEquals(1, squatterKicks.size(), squatterKicks.toString());
            assertTrue(squatterKicks.get(0).contains("account-conflict"), squatterKicks.toString());
            assertTrue(squatterKicks.get(0).contains("authenticated=false"),
                "the squatter must be logged out before the kick: " + squatterKicks);
            assertFalse(authState.isAuthenticated(squatterUuid), "the squatter's auth state must be cleared");
            assertTrue(callerKicks.isEmpty(), "the caller must not be kicked: " + callerKicks);
            assertTrue(authState.isAuthenticated(callerUuid));
            assertTrue(TestPlugin.firedEvents().stream()
                .anyMatch(fired -> fired instanceof LoginEvent login && login.getPlayer() == caller),
                "authentication must proceed to LoginEvent");
            assertEquals(List.of("connection"), released);
            assertTrue(storage.link("old").get().isEmpty());
            assertEquals(UUID_TEXT, storage.link("new").get().orElseThrow().mojangUuid());
        }
    }

    private static VerifiedSession passwordOnceRenameSession() {
        return new VerifiedSession(
            "connection", "new", "127.0.0.1",
            MojangClient.SessionResult.verified(UUID.fromString(UUID_TEXT), "new"),
            Optional.empty(), false, false, true, false, "PASSWORD_ONCE");
    }

    @Test
    void rejectedJoinDeletesTheAccountThisAttemptCreated() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("rejected-join.db"))) {
            assertTrue(storage.registerPlayer("Notch", "secret12").get());
            String token = storage.authmeToken("Notch").get().orElseThrow();
            VerifiedSessions sessions = new VerifiedSessions();
            List<String> grants = new ArrayList<>();
            LoginListener listener = listener(storage, sessions, grants);
            pendingRegistrations(listener).put("notch@127.0.0.1@" + TestUuids.of("Notch"), token);

            listener.onConnectionValidateLogin(validateEvent("Notch", false, false));

            boolean deleted = false;
            for (int attempt = 0; attempt < 50 && !deleted; attempt++) {
                deleted = !storage.isRegistered("Notch").get();
                if (!deleted) {
                    Thread.sleep(20);
                }
            }
            assertTrue(deleted, "a rejected join must delete the token-matched orphan account");
            assertTrue(pendingRegistrations(listener).isEmpty(), "the marker must be consumed");

            // Double-fire (login + configuration phases): marker already gone, so a
            // re-registered account from a later attempt must not be deleted.
            assertTrue(storage.registerPlayer("Notch", "secret12").get());
            listener.onConnectionValidateLogin(validateEvent("Notch", false, false));
            Thread.sleep(200);
            assertTrue(storage.isRegistered("Notch").get(), "a second validate fire must be a no-op");
        }
    }

    @Test
    void rejectedConfigurationPhaseValidateDeletesOrphan() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("rejected-config.db"))) {
            assertTrue(storage.registerPlayer("Notch", "secret12").get());
            String token = storage.authmeToken("Notch").get().orElseThrow();
            LoginListener listener = listener(storage, new VerifiedSessions(), new ArrayList<>());
            pendingRegistrations(listener).put("notch@127.0.0.1@" + TestUuids.of("Notch"), token);

            listener.onConnectionValidateLogin(validateEvent("Notch", false, true));

            boolean deleted = false;
            for (int attempt = 0; attempt < 50 && !deleted; attempt++) {
                deleted = !storage.isRegistered("Notch").get();
                if (!deleted) {
                    Thread.sleep(20);
                }
            }
            assertTrue(deleted, "the configuration-phase validate must delete the orphan too");
            assertTrue(pendingRegistrations(listener).isEmpty());
        }
    }

    @Test
    void joinWithMarkerStoresCookieAndFiresRegisterThenLogin() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("join-cookie.db"))) {
            assertTrue(storage.registerPlayer("Notch", "secret12").get());
            String token = storage.authmeToken("Notch").get().orElseThrow();
            AuthState authState = new AuthState();
            authState.authenticate(TestUuids.of("Notch"));
            LoginListener listener = listener(authState, storage, new VerifiedSessions(),
                ignored -> { }, ignored -> { });
            pendingRegistrations(listener).put("notch@127.0.0.1@" + TestUuids.of("Notch"), token);
            List<String> cookies = new ArrayList<>();
            Player player = player("Notch", new InetSocketAddress("127.0.0.1", 25565),
                new ArrayList<>(), TestUuids.of("Notch"), null, cookies);

            // No cookie may be attempted before join (validate-allowed path is a no-op).
            listener.onConnectionValidateLogin(validateEvent("Notch", true, false));
            assertTrue(cookies.isEmpty(), "no cookie store before join");
            assertTrue(pendingRegistrations(listener).containsKey("notch@127.0.0.1@" + TestUuids.of("Notch")),
                "validate-allowed must not consume the marker");

            listener.onPlayerJoin(joinEvent(player));

            assertEquals(2, TestPlugin.firedEvents().size());
            assertTrue(TestPlugin.firedEvents().get(0) instanceof RegisterEvent, "RegisterEvent fires first");
            assertTrue(TestPlugin.firedEvents().get(1) instanceof LoginEvent, "LoginEvent fires second");
            assertTrue(pendingRegistrations(listener).isEmpty(), "join must consume the marker");
            for (int attempt = 0; attempt < 50 && cookies.isEmpty(); attempt++) {
                Thread.sleep(20);
            }
            assertEquals(1, cookies.size(), "the account cookie must be stored at join");
        }
    }

    @Test
    void markerForDifferentFinalUuidIsNotClaimedByJoin() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("marker-uuid.db"))) {
            assertTrue(storage.registerPlayer("Notch", "secret12").get());
            String token = storage.authmeToken("Notch").get().orElseThrow();
            AuthState authState = new AuthState();
            authState.authenticate(TestUuids.of("Notch"));
            LoginListener listener = listener(authState, storage, new VerifiedSessions(),
                ignored -> { }, ignored -> { });
            // Marker minted for a different final profile UUID at the same name@IP (#40).
            pendingRegistrations(listener).put("notch@127.0.0.1@" + TestUuids.of("SomeoneElse"), token);
            Player player = player("Notch", new InetSocketAddress("127.0.0.1", 25565),
                new ArrayList<>(), TestUuids.of("Notch"), null, new ArrayList<>());

            listener.onPlayerJoin(joinEvent(player));

            assertTrue(TestPlugin.firedEvents().stream()
                    .noneMatch(fired -> fired instanceof RegisterEvent),
                "a marker for another final UUID must not fire RegisterEvent for this join");
            assertFalse(pendingRegistrations(listener).isEmpty(),
                "the other connection's marker must survive this join (left to the sweep)");
        }
    }

    @Test
    void nameRegisteredAfterCommitDoesNotKickPremiumLogin() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("recheck-after-commit.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session(true, false));
            List<String> registrations = new ArrayList<>();
            java.util.concurrent.atomic.AtomicInteger registeredChecks = new java.util.concurrent.atomic.AtomicInteger();
            // Pre-commit check sees the name free; any later re-check would (racily) see it taken.
            LoginListener listener = listener(storage, sessions, ignored -> { }, ignored -> { },
                name -> registeredChecks.incrementAndGet() > 1,
                (name, password) -> {
                    registrations.add(name);
                    return true;
                });
            AsyncPlayerPreLoginEvent event = event();

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult(),
                "the post-commit re-check must not kick after the identity commit persisted (#40)");
            assertEquals(List.of("Notch"), registrations,
                "the unique-constrained register insert is the atomic backstop, not a re-read");
        }
    }

    /**
     * Round-1 pin: a marker left by a premium auto-register attempt that disconnected
     * during configuration (validate-allowed, never joined) must NOT be consumed as a
     * successful registration by a later UNAUTHENTICATED same-name@IP retry join — no
     * Register/Login events, no cookie, and the orphan row is deleted. A fresh premium
     * auto-register attempt afterwards still works end to end.
     */
    @Test
    void staleMarkerJoinUnauthenticatedFiresNothingAndDeletesOrphan() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("stale-marker.db"))) {
            assertTrue(storage.registerPlayer("Notch", "secret12").get());
            String token = storage.authmeToken("Notch").get().orElseThrow();
            VerifiedSessions sessions = new VerifiedSessions();
            AuthState authState = new AuthState();
            List<String> grants = new ArrayList<>();
            List<String> registrations = new ArrayList<>();
            LoginListener listener = new LoginListener(plugin(), authState, storage, sessions,
                ignored -> { }, grants::add,
                name -> storage.isRegistered(name).join(),
                (name, password) -> {
                    registrations.add(name);
                    boolean created = storage.registerPlayer(name, password).join();
                    if (created) {
                        storage.setLoggedIn(name).join();
                    }
                    return created;
                }, (name, address) -> false, Runnable::run);
            pendingRegistrations(listener).put("notch@127.0.0.1@" + TestUuids.of("Notch"), token);
            List<String> cookies = new ArrayList<>();
            Player retry = player("Notch", new InetSocketAddress("127.0.0.1", 25565),
                new ArrayList<>(), TestUuids.of("Notch"), null, cookies);

            listener.onPlayerJoin(joinEvent(retry));

            assertTrue(TestPlugin.firedEvents().isEmpty(),
                "a stale marker must not fire Register/Login for an unauthenticated join");
            assertTrue(pendingRegistrations(listener).isEmpty(), "the stale marker must be consumed");
            boolean deleted = false;
            for (int attempt = 0; attempt < 50 && !deleted; attempt++) {
                deleted = !storage.isRegistered("Notch").get();
                if (!deleted) {
                    Thread.sleep(20);
                }
            }
            assertTrue(deleted, "the stale marker's orphan account must be deleted");
            Thread.sleep(200);
            assertTrue(cookies.isEmpty(), "no cookie may be stored for an unauthenticated stale-marker join");

            // Legit retry-after: a fresh premium auto-register attempt still works.
            assertTrue(sessions.put(session(true, false)));
            AsyncPlayerPreLoginEvent fresh = event();
            listener.onAsyncPreLogin(fresh);
            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, fresh.getLoginResult());
            assertEquals(List.of("Notch"), registrations);
            assertTrue(authState.isAuthenticated(TestUuids.of("Notch")));

            listener.onPlayerJoin(joinEvent(retry));

            assertEquals(2, TestPlugin.firedEvents().size());
            assertTrue(TestPlugin.firedEvents().get(0) instanceof RegisterEvent);
            assertTrue(TestPlugin.firedEvents().get(1) instanceof LoginEvent);
            for (int attempt = 0; attempt < 50 && cookies.isEmpty(); attempt++) {
                Thread.sleep(20);
            }
            assertEquals(1, cookies.size(), "the fresh authenticated join stores its cookie");
        }
    }

    @Test
    void rejectedLoginPhaseValidateLogsOutBothProfileUuids() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("validate-logout.db"))) {
            AuthState authState = new AuthState();
            UUID authenticatedUuid = UUID.fromString(UUID_TEXT);
            UUID unsafeUuid = TestUuids.of("Notch");
            authState.authenticate(authenticatedUuid);
            authState.authenticate(unsafeUuid);
            LoginListener listener = listener(authState, storage, new VerifiedSessions(),
                ignored -> { }, ignored -> { });

            listener.onConnectionValidateLogin(
                loginPhaseValidateEvent("Notch", authenticatedUuid, unsafeUuid));

            assertFalse(authState.isAuthenticated(authenticatedUuid),
                "the authenticated-profile UUID must be logged out");
            assertFalse(authState.isAuthenticated(unsafeUuid),
                "the unsafe-profile UUID (the pre-login authState key under a replaced profile) must be logged out");
        }
    }

    @Test
    void unknownUuidStillRegistersNormally() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("unknown-uuid.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session("fresh"));
            List<String> grants = new ArrayList<>();
            LoginListener listener = listener(storage, sessions, grants);
            AsyncPlayerPreLoginEvent event = event("fresh");

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult());
            assertEquals(List.of("fresh"), grants);
            assertEquals(UUID_TEXT, storage.link("fresh").get().orElseThrow().mojangUuid());
        }
    }

    @Test
    void requirePasswordOnceDoesNotCommitBeforePassword() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("password-once.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(passwordOnceSession());
            List<String> grants = new ArrayList<>();
            List<String> released = new ArrayList<>();
            LoginListener listener = listener(storage, sessions, released::add,
                name -> grants.add(name), name -> true, (name, password) -> true);
            AsyncPlayerPreLoginEvent event = event();

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult());
            assertTrue(grants.isEmpty(), "the password step must not auto-grant");
            assertTrue(released.isEmpty(), "releaseAfterAuth belongs to LoginEvent on this path");
            assertTrue(storage.classification("Notch").get().isEmpty(),
                "no classification may be committed before the password");
            assertTrue(storage.link("Notch").get().isEmpty(),
                "no link may be committed before the password");
            assertTrue(sessions.find("Notch", event.getAddress()).isPresent(),
                "the session must survive to LoginEvent for the password step");
        }
    }

    @Test
    void requirePasswordOnceCommitsAfterPasswordLogin() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("password-once-ok.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(passwordOnceSession());
            List<String> released = new ArrayList<>();
            List<String> kicks = new ArrayList<>();
            LoginListener listener = listener(storage, sessions, released::add,
                name -> { }, name -> true, (name, password) -> true);
            AsyncPlayerPreLoginEvent event = event();

            listener.onAsyncPreLogin(event);
            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult());
            assertTrue(storage.link("Notch").get().isEmpty());

            Player player = player(kicks);
            assertTrue(listener.onPasswordLogin(player), "a verified commit must grant");
            assertTrue(TestPlugin.firedEvents().stream()
                .anyMatch(fired -> fired instanceof LoginEvent login && login.getPlayer() == player),
                "a successful password login must fire the compatibility event");

            assertEquals("PREMIUM", storage.classification("Notch").get().orElseThrow());
            Storage.Link link = storage.link("Notch").get().orElseThrow();
            assertEquals(UUID_TEXT, link.mojangUuid());
            assertEquals("PASSWORD_ONCE", link.source());
            assertEquals(List.of("connection"), released);
            assertTrue(kicks.isEmpty(), "a successful commit must not kick");
            assertTrue(sessions.find("Notch", event.getAddress()).isEmpty(), "the session is one-shot");
        }
    }

    @Test
    void requirePasswordOnceCommitFailureDoesNotRelease() throws Exception {
        Storage storage = new Storage(temporaryDirectory.resolve("password-once-fail.db"));
        storage.close();
        VerifiedSessions sessions = new VerifiedSessions();
        sessions.put(passwordOnceSession());
        List<String> released = new ArrayList<>();
        List<String> kicks = new ArrayList<>();
        LoginListener listener = listener(storage, sessions, released::add,
            name -> { }, name -> true, (name, password) -> true);
        AsyncPlayerPreLoginEvent event = event();

        listener.onAsyncPreLogin(event);
        assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult(),
            "the failure belongs to LoginEvent, not pre-login");

        assertFalse(listener.onPasswordLogin(player(kicks)), "a failed commit must not grant");

        assertTrue(released.isEmpty(), "releaseAfterAuth must not run after a failed commit");
        assertTrue(TestPlugin.firedEvents().stream().noneMatch(fired -> fired instanceof LoginEvent),
            "a failed password login must not fire the compatibility event");
        assertTrue(kicks.get(0).contains("account-conflict"), kicks.toString());
        assertTrue(sessions.find("Notch", event.getAddress()).isEmpty());
    }

    @Test
    void requirePasswordOnceClassificationConflictDoesNotRelease() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("password-once-conflict.db"))) {
            // Accounted OFFLINE (account row + classification): write-once conflict stays (#14
            // replaces only classification-only squats, which have no account behind them).
            assertTrue(storage.registerOffline("Notch", "secret12").get());
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(passwordOnceSession());
            List<String> released = new ArrayList<>();
            List<String> kicks = new ArrayList<>();
            LoginListener listener = listener(storage, sessions, released::add,
                name -> { }, name -> true, (name, password) -> true);
            AsyncPlayerPreLoginEvent event = event();

            listener.onAsyncPreLogin(event);
            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult());

            assertFalse(listener.onPasswordLogin(player(kicks)), "a failed commit must not grant");

            assertTrue(released.isEmpty(), "ALREADY_DIFFERENT must not release");
            assertTrue(kicks.get(0).contains("account-conflict"), kicks.toString());
            assertEquals("OFFLINE", storage.classification("Notch").get().orElseThrow());
            assertTrue(storage.link("Notch").get().isEmpty(), "no link after a CAS conflict");
        }
    }

    @Test
    void invalidVerificationNeverAuthenticatesOnPasswordLogin() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("invalid-verification.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(invalidVerificationSession());
            AuthState authState = new AuthState();
            List<String> released = new ArrayList<>();
            List<String> kicks = new ArrayList<>();
            LoginListener listener = listener(authState, storage, sessions, released::add,
                name -> { }, name -> true, (name, password) -> true);
            AsyncPlayerPreLoginEvent event = event();

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult());
            assertTrue(storage.classification("Notch").get().isEmpty(),
                "REQUIRE_PASSWORD_ONCE must not commit classification before the password");
            assertTrue(storage.link("Notch").get().isEmpty(),
                "REQUIRE_PASSWORD_ONCE must not commit a link before the password");

            assertFalse(listener.onPasswordLogin(player(kicks)),
                "a NOT_VERIFIED session must never authenticate via password login");
            assertFalse(kicks.isEmpty(), "an invalid session must kick the player, not authenticate them");
            assertTrue(released.isEmpty(), "an invalid session must never reach the release/grant hook");
            assertFalse(authState.isAuthenticated(TestUuids.of("notch")),
                "an invalid session must never mark the player authenticated");
            assertTrue(TestPlugin.firedEvents().stream().noneMatch(fired -> fired instanceof LoginEvent),
                "an invalid session must never fire the compatibility LoginEvent");
            assertTrue(storage.classification("Notch").get().isEmpty(),
                "an invalid session must not leave a PREMIUM classification behind");
            assertTrue(storage.link("Notch").get().isEmpty(),
                "an invalid session must not leave a link behind");
            assertTrue(sessions.find("Notch", event.getAddress()).isEmpty(),
                "the session must be consumed one-shot");
        }
    }

    @Test
    void registrationHappensOnlyAfterCommit() throws Exception {
        Storage storage = new Storage(temporaryDirectory.resolve("register.db"));
        storage.close();
        VerifiedSessions sessions = new VerifiedSessions();
        sessions.put(session(true, false));
        List<String> registrations = new ArrayList<>();
        List<String> grants = new ArrayList<>();
        LoginListener listener = listener(storage, sessions, ignored -> { }, grants::add,
            name -> false, (name, password) -> {
                registrations.add(name);
                return true;
            });
        AsyncPlayerPreLoginEvent event = event();

        listener.onAsyncPreLogin(event);

        assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, event.getLoginResult());
        assertTrue(registrations.isEmpty(), "no AuthMe account may be created after a failed commit");
        assertTrue(grants.isEmpty());
    }

    @Test
    void registrationAndGrantFollowSuccessfulCommit() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("register-ok.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session(true, false));
            List<String> registrations = new ArrayList<>();
            List<String> grants = new ArrayList<>();
            AtomicBoolean committedAtRegistration = new AtomicBoolean(false);
            LoginListener listener = listener(storage, sessions, ignored -> { }, grants::add,
                name -> false, (name, password) -> {
                    committedAtRegistration.set("PREMIUM".equals(storage.classification(name).join().orElse(null))
                        && storage.link(name).join().isPresent());
                    registrations.add(name);
                    return true;
                });
            AsyncPlayerPreLoginEvent event = event();

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult());
            assertEquals(List.of("Notch"), registrations, "registration runs on the pre-login worker");
            assertTrue(committedAtRegistration.get(), "registration must observe the committed identity");
            assertEquals(List.of("Notch"), grants);
            assertTrue(TestPlugin.firedEvents().isEmpty(), "events wait for PlayerJoinEvent");

            listener.onPlayerJoin(joinEvent(player()));

            assertEquals(List.of("Notch"), registrations, "PlayerJoinEvent must not register again");
            assertEquals(2, TestPlugin.firedEvents().size());
        }
    }

    @Test
    void bannedPreLoginDoesNotRegister() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("banned.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session(true, false));
            List<String> registrations = new ArrayList<>();
            List<String> grants = new ArrayList<>();
            AuthState authState = new AuthState();
            LoginListener listener = new LoginListener(plugin(), authState, storage, sessions,
                ignored -> { }, grants::add, name -> false, (name, password) -> {
                    registrations.add(name);
                    return true;
                }, (name, address) -> true, Runnable::run);
            AsyncPlayerPreLoginEvent event = event();

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_BANNED, event.getLoginResult());
            assertTrue(registrations.isEmpty(), "a banned player must never reach registration");
            assertTrue(grants.isEmpty());
            assertFalse(authState.isAuthenticated(TestUuids.of("notch")));
            assertTrue(TestPlugin.firedEvents().isEmpty());
        }
    }

    @Test
    void defaultBanCheckRejectsIpBannedPlayerBeforeRegistration() throws Exception {
        MockBukkit.mock();
        try (Storage storage = new Storage(temporaryDirectory.resolve("ip-ban.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session(true, false));
            TestPlugin plugin = mockBukkitPlugin();
            plugin.getServer().getBanList(BanList.Type.IP)
                .addBan("127.0.0.1", "test", (Date) null, "test");
            AuthState authState = new AuthState();
            LoginListener listener =
                new LoginListener(plugin, authState, storage, sessions, ignored -> { });
            AsyncPlayerPreLoginEvent event = event();

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_BANNED, event.getLoginResult(),
                "the default production check must cover IP bans");
            assertFalse(storage.isRegistered("Notch").get(), "an IP-banned player must not get an account");
            assertFalse(authState.isAuthenticated(TestUuids.of("notch")));
            assertTrue(TestPlugin.firedEvents().isEmpty());
        } finally {
            MockBukkit.unmock();
        }
    }

    @Test
    void defaultBanCheckRejectsUuidBannedPlayerBeforeRegistration() throws Exception {
        MockBukkit.mock();
        try (Storage storage = new Storage(temporaryDirectory.resolve("uuid-ban.db"))) {
            UUID uuid = UUID.fromString(UUID_TEXT);
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session(true, false));
            TestPlugin plugin = mockBukkitPlugin();
            plugin.getServer().getBanList(BanList.Type.NAME)
                .addBan(uuid.toString(), "test", (Date) null, "test");
            AuthState authState = new AuthState();
            LoginListener listener =
                new LoginListener(plugin, authState, storage, sessions, ignored -> { });
            AsyncPlayerPreLoginEvent event = event("Notch", uuid);

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_BANNED, event.getLoginResult(),
                "the default check must cover UUID bans");
            assertFalse(storage.isRegistered("Notch").get(), "a UUID-banned player must not get an account");
            assertFalse(authState.isAuthenticated(TestUuids.of("notch")));
            assertTrue(TestPlugin.firedEvents().isEmpty());
        } finally {
            MockBukkit.unmock();
        }
    }

    // #24: cracked/claimed-name login (no verified session) whose stable UUID is banned must be
    // denied after the LOWEST profile switch, not only on the verified path.
    @Test
    void bannedStableUuidDeniedAfterProfileSwitchWithoutVerifiedSession() throws Exception {
        MockBukkit.mock();
        try (Storage storage = new Storage(temporaryDirectory.resolve("switched-uuid-ban.db"))) {
            UUID bannedStable = UUID.fromString("22222222-2222-2222-2222-222222222222");
            storage.resolveOfflineIdentity("ClaimedName", bannedStable).get();
            TestPlugin plugin = mockBukkitPlugin();
            plugin.getServer().getBanList(BanList.Type.NAME)
                .addBan(bannedStable.toString(), "test", (Date) null, "test");
            AuthState authState = new AuthState();
            LoginListener listener = new LoginListener(plugin, authState, storage, new VerifiedSessions(),
                ignored -> { }, ignored -> { }, name -> false, (name, password) -> true,
                (name, address) -> false, Runnable::run);
            listener.profileFactory = (uuid, name) -> profileProxy(name, uuid);
            AsyncPlayerPreLoginEvent event = event("ClaimedName", paperOfflineUuid("ClaimedName"));

            listener.onAsyncPreLoginProfile(event);
            assertEquals(bannedStable, event.getUniqueId(), "LOWEST must switch to the banned stable UUID");
            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult(),
                "the switch alone must not deny; the HIGHEST recheck does");

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_BANNED, event.getLoginResult(),
                "the final (post-switch) UUID must be ban-checked without a verified session");
            assertFalse(authState.isAuthenticated(bannedStable));
        } finally {
            MockBukkit.unmock();
        }
    }

    @Test
    void unbannedStableUuidAllowedAfterProfileSwitchWithoutVerifiedSession() throws Exception {
        MockBukkit.mock();
        try (Storage storage = new Storage(temporaryDirectory.resolve("switched-uuid-ok.db"))) {
            UUID stable = UUID.fromString("33333333-3333-3333-3333-333333333333");
            storage.resolveOfflineIdentity("ClaimedName", stable).get();
            TestPlugin plugin = mockBukkitPlugin();
            AuthState authState = new AuthState();
            LoginListener listener = new LoginListener(plugin, authState, storage, new VerifiedSessions(),
                ignored -> { }, ignored -> { }, name -> false, (name, password) -> true,
                (name, address) -> false, Runnable::run);
            listener.profileFactory = (uuid, name) -> profileProxy(name, uuid);
            AsyncPlayerPreLoginEvent event = event("ClaimedName", paperOfflineUuid("ClaimedName"));

            listener.onAsyncPreLoginProfile(event);
            listener.onAsyncPreLogin(event);

            assertEquals(stable, event.getUniqueId());
            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult(),
                "an unbanned switched UUID must still be allowed");
        } finally {
            MockBukkit.unmock();
        }
    }

    @Test
    void bannedUuidWithoutProfileSwitchIsLeftToPaper() throws Exception {
        MockBukkit.mock();
        try (Storage storage = new Storage(temporaryDirectory.resolve("unswitched-uuid-ban.db"))) {
            UUID original = paperOfflineUuid("ClaimedName");
            storage.resolveOfflineIdentity("ClaimedName", original).get();
            TestPlugin plugin = mockBukkitPlugin();
            plugin.getServer().getBanList(BanList.Type.NAME)
                .addBan(original.toString(), "test", (Date) null, "test");
            LoginListener listener = new LoginListener(plugin, new AuthState(), storage, new VerifiedSessions(),
                ignored -> { }, ignored -> { }, name -> false, (name, password) -> true,
                (name, address) -> false, Runnable::run);
            listener.profileFactory = (uuid, name) -> profileProxy(name, uuid);
            AsyncPlayerPreLoginEvent event = event("ClaimedName", original);

            listener.onAsyncPreLoginProfile(event);
            assertEquals(original, event.getUniqueId(), "no switch: stable UUID equals the Paper UUID");

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult(),
                "without a switch the plugin must not pre-empt Paper's own ban check");
        } finally {
            MockBukkit.unmock();
        }
    }

    private static UUID paperOfflineUuid(String name) {
        return UUID.nameUUIDFromBytes(
            ("OfflinePlayer:" + name).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void failedGrantAfterRegistrationLeavesNoEventMarker() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("grant-throws-registration.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session(true, false));
            List<String> registrations = new ArrayList<>();
            AuthState authState = new AuthState();
            LoginListener listener = new LoginListener(plugin(), authState, storage, sessions,
                ignored -> { }, name -> { throw new IllegalStateException("grant failed"); },
                name -> false, (name, password) -> {
                    registrations.add(name);
                    return true;
                }, (name, address) -> false, Runnable::run);
            AsyncPlayerPreLoginEvent event = event();

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, event.getLoginResult());
            assertEquals(List.of("Notch"), registrations, "registration may commit before a later grant throws");
            assertFalse(authState.isAuthenticated(TestUuids.of("notch")));

            listener.onPlayerJoin(joinEvent(player()));

            assertTrue(TestPlugin.firedEvents().isEmpty(),
                "a failed pre-login must leave no marker that fires RegisterEvent/LoginEvent");
        }
    }

    @Test
    void rejectedJoinClearsPendingRegistrationIntent() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("rejected-join.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session(true, false));
            List<String> registrations = new ArrayList<>();
            LoginListener listener = listener(storage, sessions, ignored -> { }, ignored -> { },
                name -> false, (name, password) -> {
                    registrations.add(name);
                    return true;
                });
            AsyncPlayerPreLoginEvent preLogin = event();

            listener.onAsyncPreLogin(preLogin);

            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, preLogin.getLoginResult());
            assertEquals(List.of("Notch"), registrations);

            listener.onConnectionValidateLogin(validateEvent("Notch", false, false));
            assertTrue(TestPlugin.firedEvents().isEmpty(), "a rejected join must not fire compatibility events");
            assertTrue(pendingRegistrations(listener).isEmpty(), "validate-rejected must consume the marker");

            PlayerJoinEvent retry = joinEvent(player(new ArrayList<>()));
            listener.onPlayerJoin(retry);

            assertEquals(List.of("Notch"), registrations, "no duplicate registration on retry");
            assertTrue(TestPlugin.firedEvents().isEmpty(), "a rejected join must not leave a stale event marker");
        }
    }

    @Test
    void registrationFailureDisallowsAtPreLogin() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("login-fail.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session(true, false));
            LoginListener listener = listener(storage, sessions, ignored -> { }, ignored -> { },
                name -> false, (name, password) -> false);
            AsyncPlayerPreLoginEvent event = event();
            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, event.getLoginResult());
            listener.onPlayerJoin(joinEvent(player()));
            assertTrue(TestPlugin.firedEvents().isEmpty(), "a failed registration must not fire events");
        }
    }

    @Test
    void registrationFailureClearsAuthenticatedState() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("register-fail-auth-state.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session(true, false));
            AuthState authState = new AuthState();
            LoginListener listener = listener(authState, storage, sessions, ignored -> { }, ignored -> { },
                name -> false, (name, password) -> false);
            AsyncPlayerPreLoginEvent preLogin = event();

            listener.onAsyncPreLogin(preLogin);

            assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, preLogin.getLoginResult());
            assertFalse(authState.isAuthenticated(TestUuids.of("Notch")),
                "a registration failure must not leave stale in-memory authentication");
            assertTrue(TestPlugin.firedEvents().stream().noneMatch(fired -> fired instanceof LoginEvent),
                "a failed registration must not fire the compatibility LoginEvent");
        }
    }

    @Test
    void autoLoginGrantMarksPlayerAuthenticated() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("auto-auth-state.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session());
            AuthState authState = new AuthState();

            listener(authState, storage, sessions, ignored -> { }, ignored -> { })
                .onAsyncPreLogin(event());

            assertTrue(authState.isAuthenticated(TestUuids.of("notch")));
        }
    }

    @Test
    void grantFailureClearsAuthenticatedState() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("grant-fail-auth-state.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session());
            AuthState authState = new AuthState();
            LoginListener listener = listener(authState, storage, sessions, ignored -> { },
                name -> { throw new RuntimeException("grant failed"); });
            AsyncPlayerPreLoginEvent event = event();

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, event.getLoginResult());
            assertFalse(authState.isAuthenticated(TestUuids.of("Notch")),
                "a player kicked at pre-login must not keep stale in-memory authentication");
        }
    }

    @Test
    void passwordOnceReleaseMarksPlayerAuthenticated() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("password-once-auth-state.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(passwordOnceSession());
            AuthState authState = new AuthState();
            LoginListener listener = listener(authState, storage, sessions, ignored -> { }, ignored -> { });

            listener.onAsyncPreLogin(event());
            assertTrue(listener.onPasswordLogin(player()));

            assertTrue(authState.isAuthenticated(TestUuids.of("notch")));
        }
    }

    @Test
    void unverifiedReconnectClearsStaleGrant() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("stale-grant-unverified.db"))) {
            AuthState authState = new AuthState();
            UUID offlineUuid = TestUuids.of("Notch");
            // Aborted verified join: authenticated at pre-login (use-premium-uuid:false, so the
            // offline UUID coincides), disconnected before join, so no quit/kick ever cleared it.
            authState.authenticate(offlineUuid);
            LoginListener listener = listener(authState, storage, new VerifiedSessions(),
                ignored -> { }, ignored -> { }, name -> true, (name, password) -> true);
            AsyncPlayerPreLoginEvent event = event("Notch", offlineUuid);

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult());
            assertFalse(authState.isAuthenticated(offlineUuid),
                "an unverified reconnect must not inherit a stale grant from an aborted verified join");
        }
    }

    @Test
    void disallowedPreLoginClearsStaleGrant() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("stale-grant-disallowed.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session());
            AuthState authState = new AuthState();
            authState.authenticate(TestUuids.of("Notch"));
            LoginListener listener = listener(authState, storage, sessions,
                ignored -> { }, ignored -> { });
            AsyncPlayerPreLoginEvent event = event();
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, "no");

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, event.getLoginResult());
            assertFalse(authState.isAuthenticated(TestUuids.of("Notch")),
                "a disallowed pre-login must not carry a stale grant into a new connection");
        }
    }

    @Test
    void passwordOncePreLoginClearsStaleGrantButKeepsSession() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("stale-grant-password-once.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(passwordOnceSession());
            AuthState authState = new AuthState();
            authState.authenticate(TestUuids.of("Notch"));
            LoginListener listener = listener(authState, storage, sessions,
                ignored -> { }, ignored -> { }, name -> true, (name, password) -> true);
            AsyncPlayerPreLoginEvent event = event();

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult());
            assertFalse(authState.isAuthenticated(TestUuids.of("Notch")),
                "password-once must not inherit a stale grant before the password is proven");
            assertTrue(sessions.find("Notch", event.getAddress()).isPresent(),
                "the password-once session itself must survive to the password login");
        }
    }

    @Test
    void nonAutoLoginPreLoginClearsStaleGrant() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("stale-grant-non-auto.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(new VerifiedSession(
                "connection", "Notch", "127.0.0.1",
                MojangClient.SessionResult.verified(UUID.fromString(UUID_TEXT), "Notch"),
                Optional.empty(), false, false, false, false, "AUTO"));
            AuthState authState = new AuthState();
            authState.authenticate(TestUuids.of("Notch"));
            LoginListener listener = listener(authState, storage, sessions,
                ignored -> { }, ignored -> { });
            AsyncPlayerPreLoginEvent event = event();

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult());
            assertFalse(authState.isAuthenticated(TestUuids.of("Notch")),
                "a non-auto-login verified session must not inherit a stale grant");
        }
    }

    @Test
    void commitConflictPreLoginClearsStaleGrant() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("stale-grant-conflict.db"))) {
            // Accounted OFFLINE (account row + classification): write-once conflict stays (#14
            // replaces only classification-only squats, which have no account behind them).
            assertTrue(storage.registerOffline("Notch", "secret12").get());
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session());
            AuthState authState = new AuthState();
            authState.authenticate(TestUuids.of("Notch"));
            LoginListener listener = listener(authState, storage, sessions,
                ignored -> { }, ignored -> { });
            AsyncPlayerPreLoginEvent event = event();

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, event.getLoginResult());
            assertFalse(authState.isAuthenticated(TestUuids.of("Notch")),
                "a commit conflict must not leave a stale grant behind");
        }
    }

    @Test
    void alreadyRegisteredPreLoginClearsStaleGrant() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("stale-grant-registered.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session(true, false));
            AuthState authState = new AuthState();
            authState.authenticate(TestUuids.of("Notch"));
            LoginListener listener = listener(authState, storage, sessions,
                ignored -> { }, ignored -> { }, name -> true, (name, password) -> true);
            AsyncPlayerPreLoginEvent event = event();

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, event.getLoginResult());
            assertFalse(authState.isAuthenticated(TestUuids.of("Notch")),
                "an already-registered rejection must not leave a stale grant behind");
        }
    }

    @Test
    void registrationHappensOnPreLoginWorker() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("worker.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(session(true, false));
            List<String> registrationThreads = new ArrayList<>();
            LoginListener listener = new LoginListener(plugin(), new AuthState(), storage, sessions,
                ignored -> { }, ignored -> { }, name -> false, (name, password) -> {
                    registrationThreads.add(Thread.currentThread().getName());
                    return true;
                }, (name, address) -> false, Runnable::run);
            AsyncPlayerPreLoginEvent event = event();

            Thread worker = new Thread(() -> listener.onAsyncPreLogin(event), "pre-login-worker");
            worker.start();
            worker.join();

            assertEquals(List.of("pre-login-worker"), registrationThreads);
            assertTrue(TestPlugin.firedEvents().isEmpty(), "events must wait for PlayerJoinEvent");

            listener.onPlayerJoin(joinEvent(player()));

            assertEquals(List.of("pre-login-worker"), registrationThreads, "onPlayerJoin must not register");
            assertEquals(1, TestPlugin.firedEvents().stream().filter(RegisterEvent.class::isInstance).count());
            assertEquals(1, TestPlugin.firedEvents().stream().filter(LoginEvent.class::isInstance).count());
        }
    }

    @Test
    void passwordOnceCommitRunsOnCallingThreadAndSchedulesMainCallbacks() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("password-once-main.db"))) {
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(passwordOnceSession());
            List<Runnable> mainCallbacks = new ArrayList<>();
            AuthState authState = new AuthState();
            LoginListener listener = new LoginListener(plugin(), authState, storage, sessions,
                ignored -> { }, ignored -> { }, name -> true, (name, password) -> true,
                (name, address) -> false, mainCallbacks::add);
            List<String> kicks = new ArrayList<>();
            AtomicReference<String> callerThread = new AtomicReference<>();
            AtomicReference<String> classification = new AtomicReference<>();
            AtomicBoolean granted = new AtomicBoolean();

            Thread worker = new Thread(() -> {
                callerThread.set(Thread.currentThread().getName());
                granted.set(listener.onPasswordLogin(player(kicks)));
                classification.set(storage.classification("Notch").join().orElse(null));
            }, "password-worker");
            worker.start();
            worker.join();

            assertTrue(granted.get());
            assertEquals("password-worker", callerThread.get());
            assertEquals("PREMIUM", classification.get(), "commit must finish on the calling thread");
            assertEquals(3, mainCallbacks.size(), "auth state, release and event must be queued for main");
            assertFalse(authState.isAuthenticated(TestUuids.of("notch")),
                "no auth side effect before main callbacks run");
            assertTrue(kicks.isEmpty(), kicks.toString());
            assertTrue(TestPlugin.firedEvents().isEmpty(), "events must not fire on the worker thread");

            mainCallbacks.forEach(Runnable::run);

            assertTrue(authState.isAuthenticated(TestUuids.of("notch")));
            assertTrue(kicks.isEmpty(), kicks.toString());
            assertEquals(1, TestPlugin.firedEvents().stream().filter(LoginEvent.class::isInstance).count());
        }
    }

    @Test
    void passwordOnceCommitFailureQueuesKickAndLogout() throws Exception {
        Storage storage = new Storage(temporaryDirectory.resolve("password-once-main-fail.db"));
        storage.close();
        VerifiedSessions sessions = new VerifiedSessions();
        sessions.put(passwordOnceSession());
        List<Runnable> mainCallbacks = new ArrayList<>();
        AuthState authState = new AuthState();
        LoginListener listener = new LoginListener(plugin(), authState, storage, sessions,
            ignored -> { }, ignored -> { }, name -> true, (name, password) -> true,
            (name, address) -> false, mainCallbacks::add);
        List<String> kicks = new ArrayList<>();

        assertFalse(listener.onPasswordLogin(player(kicks)));
        assertEquals(2, mainCallbacks.size(), "kick and logout must be queued for main");
        assertTrue(kicks.isEmpty(), kicks.toString());

        mainCallbacks.forEach(Runnable::run);

        assertEquals(1, kicks.size());
        assertFalse(authState.isAuthenticated(TestUuids.of("notch")));
        assertTrue(TestPlugin.firedEvents().stream().noneMatch(fired -> fired instanceof LoginEvent));
    }

    private static PlayerJoinEvent joinEvent(Player player) {
        return new PlayerJoinEvent(player, Component.text("hi"));
    }

    /** Validate event via a login- or configuration-phase connection carrying the profile name at 127.0.0.1. */
    private static PlayerConnectionValidateLoginEvent validateEvent(String name, boolean allowed,
                                                                      boolean configurationPhase) throws Exception {
        com.destroystokyo.paper.profile.PlayerProfile profile =
            (com.destroystokyo.paper.profile.PlayerProfile) Proxy.newProxyInstance(
                com.destroystokyo.paper.profile.PlayerProfile.class.getClassLoader(),
                new Class<?>[]{com.destroystokyo.paper.profile.PlayerProfile.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> name;
                    case "getId" -> TestUuids.of(name);
                    default -> null;
                });
        java.net.SocketAddress address = new InetSocketAddress("127.0.0.1", 25565);
        PlayerConnection connection = configurationPhase
            ? (PlayerConnection) Proxy.newProxyInstance(PlayerConfigurationConnection.class.getClassLoader(),
                new Class<?>[]{PlayerConfigurationConnection.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getProfile" -> profile;
                    case "getAddress", "getClientAddress" -> address;
                    case "isConnected" -> true;
                    default -> null;
                })
            : (PlayerLoginConnection) Proxy.newProxyInstance(PlayerLoginConnection.class.getClassLoader(),
                new Class<?>[]{PlayerLoginConnection.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAuthenticatedProfile" -> profile;
                    case "getUnsafeProfile" -> profile;
                    case "getAddress", "getClientAddress" -> address;
                    case "isConnected" -> true;
                    case "retrieveCookie" -> java.util.concurrent.CompletableFuture.completedFuture(null);
                    default -> null;
                });
        return new PlayerConnectionValidateLoginEvent(connection, allowed ? null : Component.text("no"));
    }

    /** Rejected login-phase validate event whose authenticated and unsafe profiles carry different UUIDs. */
    private static PlayerConnectionValidateLoginEvent loginPhaseValidateEvent(String name,
                                                                                  UUID authenticatedUuid,
                                                                                  UUID unsafeUuid) {
        java.net.SocketAddress address = new InetSocketAddress("127.0.0.1", 25565);
        PlayerLoginConnection connection = (PlayerLoginConnection) Proxy.newProxyInstance(
            PlayerLoginConnection.class.getClassLoader(), new Class<?>[]{PlayerLoginConnection.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getAuthenticatedProfile" -> profileProxy(name, authenticatedUuid);
                case "getUnsafeProfile" -> profileProxy(name, unsafeUuid);
                case "getAddress", "getClientAddress" -> address;
                case "isConnected" -> true;
                case "retrieveCookie" -> java.util.concurrent.CompletableFuture.completedFuture(null);
                default -> null;
            });
        return new PlayerConnectionValidateLoginEvent(connection, Component.text("no"));
    }

    private static com.destroystokyo.paper.profile.PlayerProfile profileProxy(String name, UUID uuid) {
        return (com.destroystokyo.paper.profile.PlayerProfile) Proxy.newProxyInstance(
            com.destroystokyo.paper.profile.PlayerProfile.class.getClassLoader(),
            new Class<?>[]{com.destroystokyo.paper.profile.PlayerProfile.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> name;
                case "getId" -> uuid;
                default -> null;
            });
    }

    private static LoginListener listener(Storage storage, VerifiedSessions sessions, List<String> grants) {
        return listener(storage, sessions, ignored -> { }, grants::add, name -> true,
            (name, password) -> true);
    }

    private static LoginListener listener(Storage storage, VerifiedSessions sessions,
                                                Consumer<String> released, Consumer<String> grant) {
        return listener(storage, sessions, released, grant, name -> true, (name, password) -> true);
    }

    private static LoginListener listener(Storage storage, VerifiedSessions sessions,
                                                Consumer<String> released, Consumer<String> grant,
                                                Predicate<String> isRegistered,
                                                BiPredicate<String, String> register) {
        return listener(new AuthState(), storage, sessions, released, grant, isRegistered, register);
    }

    private static LoginListener listener(AuthState authState, Storage storage, VerifiedSessions sessions,
                                                Consumer<String> released, Consumer<String> grant) {
        return listener(authState, storage, sessions, released, grant, name -> true,
            (name, password) -> true);
    }

    private static LoginListener listener(AuthState authState, Storage storage, VerifiedSessions sessions,
                                                Consumer<String> released, Consumer<String> grant,
                                                Predicate<String> isRegistered,
                                                BiPredicate<String, String> register) {
        return new LoginListener(plugin(), authState, storage, sessions, released, grant, isRegistered, register,
            (name, address) -> false, Runnable::run);
    }

    private static AsyncPlayerPreLoginEvent event() throws Exception {
        return event("Notch");
    }

    private static AsyncPlayerPreLoginEvent event(String name) throws Exception {
        return event(name, TestUuids.of(name));
    }

    private static AsyncPlayerPreLoginEvent event(String name, UUID uniqueId) throws Exception {
        // Supplying a profile avoids Bukkit.createProfile(), which needs a live Server.
        com.destroystokyo.paper.profile.PlayerProfile profile = (com.destroystokyo.paper.profile.PlayerProfile)
            Proxy.newProxyInstance(com.destroystokyo.paper.profile.PlayerProfile.class.getClassLoader(),
                new Class<?>[]{com.destroystokyo.paper.profile.PlayerProfile.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> name;
                    case "getId" -> uniqueId;
                    default -> null;
                });
        return new AsyncPlayerPreLoginEvent(name, InetAddress.getByName("127.0.0.1"), uniqueId, true, profile);
    }

    private static Player player() {
        return player(new ArrayList<>());
    }

    private static Player player(List<String> kicks) {
        return player("Notch", new InetSocketAddress("127.0.0.1", 25565), kicks);
    }

    private static Player player(String name, InetSocketAddress address, List<String> kicks) {
        return player(name, address, kicks, TestUuids.of(name));
    }

    private static Player player(String name, InetSocketAddress address, List<String> kicks, UUID uuid) {
        return player(name, address, kicks, uuid, null);
    }

    private static Player player(String name, InetSocketAddress address, List<String> kicks, UUID uuid,
                                   java.util.function.Supplier<Boolean> authenticatedAtKick) {
        return player(name, address, kicks, uuid, authenticatedAtKick, null);
    }

    private static Player player(String name, InetSocketAddress address, List<String> kicks, UUID uuid,
                                   java.util.function.Supplier<Boolean> authenticatedAtKick, List<String> cookies) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> name;
                case "getUniqueId" -> uuid;
                case "getAddress" -> address;
                case "storeCookie" -> {
                    if (cookies != null) {
                        cookies.add(args[1] == null ? null : new String((byte[]) args[1], java.nio.charset.StandardCharsets.UTF_8));
                    }
                    yield null;
                }
                case "kick" -> {
                    String probe = authenticatedAtKick == null ? ""
                        : ":authenticated=" + Boolean.TRUE.equals(authenticatedAtKick.get());
                    kicks.add("kick:" + MiniMessage.miniMessage().serialize((Component) args[0]) + probe);
                    yield null;
                }
                case "kickPlayer" -> {
                    kicks.add("kickPlayer:" + args[0]);
                    yield null;
                }
                default -> null;
            });
    }

    @SuppressWarnings("unchecked")
    private static java.util.Map<String, String> pendingRegistrations(LoginListener listener) throws Exception {
        Field field = LoginListener.class.getDeclaredField("pendingRegistrations");
        field.setAccessible(true);
        return (java.util.Map<String, String>) field.get(listener);
    }

    private static VerifiedSession session() {
        return session(false, false);
    }

    private static VerifiedSession session(String name) {
        return new VerifiedSession(
            "connection", name, "127.0.0.1",
            MojangClient.SessionResult.verified(UUID.fromString(UUID_TEXT), name),
            Optional.empty(), false, false, false, true, "AUTO");
    }

    private static VerifiedSession passwordOnceSession() {
        return session(false, true);
    }

    private static VerifiedSession invalidVerificationSession() {
        return new VerifiedSession(
            "connection",
            "Notch",
            "127.0.0.1",
            new MojangClient.SessionResult(MojangClient.SessionStatus.NOT_VERIFIED,
                UUID.fromString(UUID_TEXT), "Notch", "not-verified"),
            Optional.empty(),
            false,
            false,
            true,
            false,
            "PASSWORD_ONCE"
        );
    }

    private static VerifiedSession session(boolean shouldRegister, boolean requiresPasswordOnce) {
        return new VerifiedSession(
            "connection",
            "Notch",
            "127.0.0.1",
            MojangClient.SessionResult.verified(UUID.fromString(UUID_TEXT), "Notch"),
            Optional.empty(),
            false,
            shouldRegister,
            requiresPasswordOnce,
            !requiresPasswordOnce,
            requiresPasswordOnce ? "PASSWORD_ONCE" : "AUTO"
        );
    }

    /** Disabled plugin stub with a recording server; no MockBukkit, no vendor singleton. */
    private static Plugin plugin() {
        TestPlugin plugin = TestPlugin.create();
        plugin.getConfig().set("messages.account-conflict", "<red>account-conflict</red>");
        return plugin;
    }

    /** Same stub, with MockBukkit's server injected so the default ban check sees real ban lists. */
    private static TestPlugin mockBukkitPlugin() throws Exception {
        TestPlugin plugin = TestPlugin.create();
        Field server = JavaPlugin.class.getDeclaredField("server");
        server.setAccessible(true);
        server.set(plugin, Bukkit.getServer());
        plugin.getConfig().set("messages.account-conflict", "<red>account-conflict</red>");
        return plugin;
    }
}
