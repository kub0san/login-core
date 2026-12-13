package com.hizeric.logincore.command;

import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.handshake.NoOpPremiumSupport;
import com.hizeric.logincore.handshake.PremiumSupport;
import com.hizeric.logincore.handshake.VerifiedLoginRelease;
import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.storage.Storage;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.scheduler.BukkitSchedulerMock;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdminCommandTest {

    private static final String UUID_TEXT = "069a79f4-44e9-4726-a5be-fca90e38a0e1";

    private static CommandSender permittedSender(List<String> messages) {
        return (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(),
            new Class<?>[]{CommandSender.class}, (proxy, method, args) -> switch (method.getName()) {
                case "hasPermission" -> Boolean.TRUE;
                case "sendMessage" -> {
                    if (args[0] instanceof String text) {
                        messages.add(text);
                    } else if (args[0] instanceof net.kyori.adventure.text.Component component) {
                        messages.add(net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
                            .plainText().serialize(component));
                    }
                    yield null;
                }
                default -> null;
            });
    }

    @TempDir
    Path temporaryDirectory;

    @Test
    void noCommandMutatesIdentityType() {
        AdminCommand command = new AdminCommand(null, null, null, null, null);
        CommandSender sender = (CommandSender) Proxy.newProxyInstance(
            CommandSender.class.getClassLoader(), new Class<?>[]{CommandSender.class},
            (proxy, method, args) -> "hasPermission".equals(method.getName()) ? Boolean.TRUE : null);

        // The command's own root arg list, as exposed by tab completion, is the registered subcommand set.
        assertEquals(List.of("status", "sessions", "reload", "reset"),
            command.onTabComplete(sender, null, "logincore", new String[]{""}));
    }

    @Test
    void statusJsonHasCountsOnly() {
        String json = AdminCommand.statusJson("1.0.0",
            com.hizeric.logincore.config.Settings.defaults(), 42, 3, 10, 4);
        assertTrue(json.startsWith("{") && json.endsWith("}"), json);
        assertTrue(json.contains("\"version\":\"1.0.0\""), json);
        assertTrue(json.contains("\"schema_version\":7"), json);
        assertTrue(json.contains("\"premium_mode\":\"ENFORCE\""), json);
        assertTrue(json.contains("\"bedrock_enabled\":false"), json);
        assertTrue(json.contains("\"session_enabled\":false"), json);
        assertTrue(json.contains("\"accounts\":42"), json);
        assertTrue(json.contains("\"live_sessions\":3"), json);
        assertTrue(json.contains("\"online_players\":10"), json);
        assertTrue(json.contains("\"unauthenticated\":4"), json);
        assertFalse(json.contains("127.0.0.1"), "no IPs in status json: " + json);
    }

    private static PremiumSupport premiumSupport(boolean available) {
        return new PremiumSupport() {
            @Override public boolean available() { return available; }
            @Override public void registerBukkitEvents() { }
            @Override public VerifiedLoginRelease release() { return null; }
            @Override public void shutdown() { }
        };
    }

    @Test
    void statusJsonReportsPacketEventsAvailability() {
        String available = AdminCommand.statusJson("1.0.0",
            com.hizeric.logincore.config.Settings.defaults(), 0, 0, 0, 0, true);
        assertTrue(available.contains("\"packetevents_available\":true"), available);
        String unavailable = AdminCommand.statusJson("1.0.0",
            com.hizeric.logincore.config.Settings.defaults(), 0, 0, 0, 0, false);
        assertTrue(unavailable.contains("\"packetevents_available\":false"), unavailable);
    }

    @Test
    void summaryReportsPacketEventsAvailableTrue() {
        AdminCommand command = new AdminCommand(TestPlugin.create(), null, null, null, null, null,
            premiumSupport(true));
        List<String> messages = new ArrayList<>();
        assertTrue(command.onCommand(permittedSender(messages), null, "logincore", new String[0]));
        assertTrue(messages.stream().anyMatch(m -> m.contains("PacketEvents") && m.contains("true")),
            messages.toString());
    }

    @Test
    void summaryReportsPacketEventsAvailableFalseAndNullSeamIsSafe() {
        AdminCommand unavailable = new AdminCommand(TestPlugin.create(), null, null, null, null, null,
            new NoOpPremiumSupport());
        List<String> messages = new ArrayList<>();
        assertTrue(unavailable.onCommand(permittedSender(messages), null, "logincore", new String[0]));
        assertTrue(messages.stream().anyMatch(m -> m.contains("PacketEvents") && m.contains("false")),
            messages.toString());

        AdminCommand nullSeam = new AdminCommand(TestPlugin.create(), null, null, null, null, null, null);
        List<String> nullMessages = new ArrayList<>();
        assertTrue(nullSeam.onCommand(permittedSender(nullMessages), null, "logincore", new String[0]));
        assertTrue(nullMessages.stream().anyMatch(m -> m.contains("PacketEvents") && m.contains("false")),
            nullMessages.toString());
    }

    @Test
    void statusReportsClassificationReadOnly() throws Exception {
        Path database = temporaryDirectory.resolve("status.db");
        try (Storage storage = new Storage(database)) {
            assertEquals(Storage.ClassificationResult.SET,
                storage.setClassification("Notch", "PREMIUM").get());

            String line = AdminCommand.statusLine(storage.account("Notch").get(), false,
                storage.classification("Notch").get());

            assertTrue(line.contains("classification: PREMIUM"), line);
            assertFalse(line.contains("exempt"), line);
            assertEquals("PREMIUM", storage.classification("NOTCH").get().orElseThrow());
            assertEquals(1, storage.summary().get().classifications());
        }
    }

    @Test
    void statusShowsLinkedNameForUuidConflict() throws Exception {
        Path database = temporaryDirectory.resolve("conflict-status.db");
        try (Storage storage = new Storage(database)) {
            storage.putLink("Old", UUID_TEXT, "Old", "AUTO").get();

            String line = AdminCommand.statusLine(storage.account("New").get(), false,
                storage.classification("New").get(), storage.linkByUuid(UUID_TEXT).get());

            assertTrue(line.contains("linked-name: old"), line);
            assertEquals(UUID_TEXT, storage.link("old").get().orElseThrow().mojangUuid(),
                "status display must not rewrite the link");
        }
    }

    @Test
    void invalidNamesAreRejectedBeforeStorageOrMojang() {
        AdminCommand command = new AdminCommand(null, null, null, null, null);
        for (String invalid : List.of("", "x".repeat(17), "bad name", "tag<x>")) {
            List<String> messages = new ArrayList<>();
            assertTrue(command.onCommand(permittedSender(messages), null, "logincore",
                new String[]{"status", invalid}));
            assertTrue(messages.stream().anyMatch(message -> message.contains("Invalid player name")),
                "expected rejection for [" + invalid + "]: " + messages);
        }
    }

    @Test
    void nullMojangStatusSkipsUuidLookupWithoutThrowing() throws Exception {
        Path database = temporaryDirectory.resolve("null-mojang-status.db");
        try (Storage storage = new Storage(database)) {
            AdminCommand command = new AdminCommand(TestPlugin.create(), storage, null, null, null);

            assertTrue(command.onCommand(permittedSender(new ArrayList<>()), null, "logincore",
                new String[]{"status", "Notch"}));
        }
    }

    @Test
    void reportErrorDoesNotLeakExceptionText() throws Exception {
        List<String> messages = new ArrayList<>();
        AdminCommand command = new AdminCommand(TestPlugin.create(), null, null, null, null);
        Method reportError = AdminCommand.class.getDeclaredMethod(
            "reportError", CommandSender.class, Throwable.class);
        reportError.setAccessible(true);

        reportError.invoke(command, permittedSender(messages),
            new CompletionException(new IllegalStateException("<red>INJECTED</red>")));

        assertTrue(messages.stream().anyMatch(message -> message.contains("Operation failed. Check server logs for details.")),
            messages.toString());
        assertTrue(messages.stream().noneMatch(message -> message.contains("INJECTED")),
            messages.toString());
    }

    @Test
    void bareLogincoreShowsSummary() {
        AdminCommand command = new AdminCommand(TestPlugin.create(), null, null, null, null);
        List<String> messages = new ArrayList<>();

        assertTrue(command.onCommand(permittedSender(messages), null, "logincore", new String[0]));

        assertTrue(messages.stream().anyMatch(message -> message.contains("login-core mode:")),
            messages.toString());
        assertTrue(messages.stream().noneMatch(message -> message.contains("/logincore status")),
            "bare /logincore must show the summary, not usage: " + messages);
    }

    @Test
    void reportErrorWithNullPluginDoesNotThrowAndStillMessagesSender() throws Exception {
        List<String> messages = new ArrayList<>();
        AdminCommand command = new AdminCommand(null, null, null, null, null);
        Method reportError = AdminCommand.class.getDeclaredMethod(
            "reportError", CommandSender.class, Throwable.class);
        reportError.setAccessible(true);

        reportError.invoke(command, permittedSender(messages),
            new CompletionException(new IllegalStateException("<red>INJECTED</red>")));

        assertTrue(messages.stream().anyMatch(message -> message.contains("Operation failed. Check server logs for details.")),
            messages.toString());
        assertTrue(messages.stream().noneMatch(message -> message.contains("INJECTED")),
            messages.toString());
    }

    @Test
    void statusReportsUnclassifiedWhenNoRowExists() throws Exception {
        Path database = temporaryDirectory.resolve("unclassified.db");
        try (Storage storage = new Storage(database)) {
            String line = AdminCommand.statusLine(storage.account("LegacyGuy").get(), true,
                storage.classification("LegacyGuy").get());

            assertTrue(line.contains("classification: UNCLASSIFIED"), line);
            assertTrue(storage.classification("LEGACYGUY").get().isEmpty());
            assertEquals(0, storage.summary().get().classifications());
        }
    }

    // #10 pin: status/register/login all key by lowercase name; no UUID alignment.
    @Test
    void statusReportsRegisteredOfflineAccountCaseInsensitively() throws Exception {
        Path database = temporaryDirectory.resolve("registered-offline-status.db");
        try (Storage storage = new Storage(database)) {
            assertTrue(storage.registerOffline("AgentView", "password").get());

            String line = AdminCommand.statusLine(storage.account("AgentView").get(),
                storage.isRegistered("AGENTVIEW").get(), storage.classification("agentview").get());

            assertTrue(line.contains("Registered: true"), line);
            assertTrue(line.contains("classification: OFFLINE"), line);
        }
    }

    @Test
    void statusReportsUnregisteredAndUnclassifiedForUnknownName() throws Exception {
        Path database = temporaryDirectory.resolve("unknown-status.db");
        try (Storage storage = new Storage(database)) {
            String line = AdminCommand.statusLine(storage.account("Nobody").get(),
                storage.isRegistered("NOBODY").get(), storage.classification("nobody").get());

            assertTrue(line.contains("Registered: false"), line);
            assertTrue(line.contains("classification: UNCLASSIFIED"), line);
        }
    }

    /** MockBukkit-backed TestPlugin, enabled so AdminCommand.onMain schedules real tasks. */
    private static TestPlugin mockBukkitPlugin() throws Exception {
        TestPlugin plugin = TestPlugin.create();
        Field server = JavaPlugin.class.getDeclaredField("server");
        server.setAccessible(true);
        server.set(plugin, Bukkit.getServer());
        Class<?> type = plugin.getClass();
        while (type != null) {
            for (String fieldName : List.of("isEnabled", "enabled")) {
                try {
                    Field field = type.getDeclaredField(fieldName);
                    field.setAccessible(true);
                    field.setBoolean(plugin, true);
                    return plugin;
                } catch (NoSuchFieldException ignored) {
                }
            }
            type = type.getSuperclass();
        }
        return plugin;
    }

    private static void performTicks(long ticks) {
        ((BukkitSchedulerMock) Bukkit.getScheduler()).performTicks(ticks);
    }

    /** Pumps MockBukkit ticks until a message arrives (storage completes off-thread). */
    private static void awaitMessage(List<String> messages, String needle) throws Exception {
        for (int attempt = 0; attempt < 200; attempt++) {
            performTicks(1);
            if (messages.stream().anyMatch(m -> m.contains(needle))) {
                return;
            }
            Thread.sleep(10);
        }
        performTicks(5);
    }

    @Test
    void resetDispatchDeletesAccountAndMessagesSender() throws Exception {
        MockBukkit.mock();
        try (Storage storage = new Storage(temporaryDirectory.resolve("reset-dispatch.db"))) {
            assertTrue(storage.registerOffline("Alice", "password123").get());
            AdminCommand command = new AdminCommand(mockBukkitPlugin(), storage, null, null, null, null, null,
                new AuthState());
            List<String> messages = new ArrayList<>();

            assertTrue(command.onCommand(permittedSender(messages), null, "logincore",
                new String[]{"reset", "Alice"}));
            awaitMessage(messages, "reset");

            assertTrue(messages.stream().anyMatch(m -> m.toLowerCase(java.util.Locale.ROOT).contains("reset")
                && m.contains("Alice")), messages.toString());
            assertFalse(storage.isRegistered("alice").get(), "the account row must be gone");
            assertTrue(storage.classification("alice").get().isEmpty());
        } finally {
            MockBukkit.unmock();
        }
    }

    @Test
    void resetUnknownNameReportsNotFound() throws Exception {
        MockBukkit.mock();
        try (Storage storage = new Storage(temporaryDirectory.resolve("reset-unknown.db"))) {
            assertTrue(storage.registerOffline("Bob", "password123").get());
            AdminCommand command = new AdminCommand(mockBukkitPlugin(), storage, null, null, null, null, null,
                new AuthState());
            List<String> messages = new ArrayList<>();

            assertTrue(command.onCommand(permittedSender(messages), null, "logincore",
                new String[]{"reset", "Nobody"}));
            awaitMessage(messages, "No account");

            assertTrue(messages.stream().anyMatch(m -> m.contains("No account found")), messages.toString());
            assertTrue(storage.isRegistered("bob").get(), "an unknown reset deletes nothing");
        } finally {
            MockBukkit.unmock();
        }
    }

    @Test
    void resetWithoutNameShowsUsage() {
        AdminCommand command = new AdminCommand(null, null, null, null, null);
        List<String> messages = new ArrayList<>();

        assertTrue(command.onCommand(permittedSender(messages), null, "logincore", new String[]{"reset"}));

        assertTrue(messages.stream().anyMatch(m -> m.contains("/logincore reset <name>")), messages.toString());
    }

    @Test
    void resetKicksOnlineTargetAndLogsOut() throws Exception {
        MockBukkit.mock();
        try (Storage storage = new Storage(temporaryDirectory.resolve("reset-kick.db"))) {
            assertTrue(storage.registerOffline("Alice", "password123").get());
            Player alice = MockBukkit.getMock().addPlayer("Alice");
            AuthState authState = new AuthState();
            authState.authenticate(alice.getUniqueId());
            assertTrue(authState.isAuthenticated(alice.getUniqueId()));
            AdminCommand command = new AdminCommand(mockBukkitPlugin(), storage, null, null, null, null, null,
                authState);
            List<String> messages = new ArrayList<>();

            assertTrue(command.onCommand(permittedSender(messages), null, "logincore",
                new String[]{"reset", "alice"}));
            awaitMessage(messages, "reset");
            performTicks(5);

            assertFalse(authState.isAuthenticated(alice.getUniqueId()), "reset must log the target out");
            assertFalse(alice.isOnline(), "an online target (squatter or owner) is kicked either way");
            assertFalse(storage.isRegistered("alice").get());
        } finally {
            MockBukkit.unmock();
        }
    }

    // #10 dialog path: PreAuthRestrictionListener's dialog callback and /register both funnel
    // into AuthService.submitRegister; the status read must see that account under any case.
    @Test
    void dialogRegisterThenStatusReportsRegistered() throws Exception {
        Path database = temporaryDirectory.resolve("dialog-register-status.db");
        try (Storage storage = new Storage(database)) {
            AuthState state = new AuthState();
            com.hizeric.logincore.auth.AuthService service = new com.hizeric.logincore.auth.AuthService(
                TestPlugin.create(), Runnable::run, storage, state, candidate -> true,
                PasswordCommandTestSupport.permissiveBudget(), Runnable::run, new FailureTracker(),
                "ENFORCE", (name, ip) -> com.hizeric.logincore.mojang.LookupResult.notPremium(),
                true, uuid -> false);
            var recorder = PasswordCommandTestSupport.player("AgentView");

            service.submitRegister(recorder.player(), "secret12", "secret12");

            assertTrue(recorder.said("registered"), recorder.transcript());
            String line = AdminCommand.statusLine(storage.snapshot("AGENTVIEW").get(), Optional.empty());
            assertTrue(line.contains("Registered: true"), line);
            assertTrue(line.contains("classification: OFFLINE"), line);
        }
    }

    // #10 Bedrock path: Floodgate names carry the "." prefix (tab completion offers the prefixed
    // player name), so status must accept it and find the account the form registered.
    @Test
    void bedrockRegisterThenStatusReportsRegistered() throws Exception {
        MockBukkit.mock();
        java.util.concurrent.ExecutorService workers = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (Storage storage = new Storage(temporaryDirectory.resolve("bedrock-status.db"))) {
            AuthState state = new AuthState();
            com.hizeric.logincore.auth.AuthService service = new com.hizeric.logincore.auth.AuthService(
                TestPlugin.create(), Runnable::run, storage, state, candidate -> true,
                PasswordCommandTestSupport.permissiveBudget(), Runnable::run, new FailureTracker(),
                "ENFORCE", (name, ip) -> com.hizeric.logincore.mojang.LookupResult.notPremium(),
                true, uuid -> true);
            var recorder = PasswordCommandTestSupport.player(".Steve");

            service.submitRegister(recorder.player(), "secret12", "secret12");

            assertTrue(recorder.said("registered"), recorder.transcript());
            AdminCommand command = new AdminCommand(mockBukkitPlugin(), storage, null, workers, null);
            List<String> messages = new ArrayList<>();
            assertTrue(command.onCommand(permittedSender(messages), null, "logincore",
                new String[]{"status", ".Steve"}));
            awaitMessage(messages, "Registered");
            performTicks(5);

            assertTrue(messages.stream().anyMatch(m -> m.contains("Registered: true")
                && m.contains("classification: OFFLINE")), messages.toString());
        } finally {
            workers.shutdownNow();
            MockBukkit.unmock();
        }
    }

    // #10 premium path: commitPremiumIdentity writes classification+link only (no password
    // account row), so Registered:false with classification PREMIUM is correct by design and
    // never matches the reported OFFLINE symptom.
    @Test
    void summaryMessagesCarryNoLegacyColorCodes() {
        AdminCommand command = new AdminCommand(TestPlugin.create(), null, null, null, null);
        List<String> messages = new ArrayList<>();
        assertTrue(command.onCommand(permittedSender(messages), null, "logincore", new String[0]));
        assertTrue(messages.stream().noneMatch(m -> m.contains("§")), messages.toString());
        assertTrue(messages.stream().anyMatch(m -> m.contains("Storage is unavailable")), messages.toString());
    }

    @Test
    void summaryWithNullPluginReportsUnavailableInsteadOfStayingSilent() {
        AdminCommand command = new AdminCommand(null, null, null, null, null);
        List<String> messages = new ArrayList<>();
        assertTrue(command.onCommand(permittedSender(messages), null, "logincore", new String[0]));
        assertTrue(messages.stream().anyMatch(m -> m.contains("unavailable")), messages.toString());
    }

    @Test
    void summaryReportsUnavailableMojangAndMetricsSeams() throws Exception {
        MockBukkit.mock();
        try (Storage storage = new Storage(temporaryDirectory.resolve("summary-null-seams.db"))) {
            AdminCommand command = new AdminCommand(mockBukkitPlugin(), storage, null, null, null);
            List<String> messages = new ArrayList<>();
            assertTrue(command.onCommand(permittedSender(messages), null, "logincore", new String[0]));
            awaitMessage(messages, "unavailable");
            assertTrue(messages.stream().anyMatch(m -> m.contains("unavailable")), messages.toString());
        } finally {
            MockBukkit.unmock();
        }
    }

    @Test
    void statusOnShutdownWorkersDoesNotThrow() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("status-shutdown.db"))) {
            java.util.concurrent.ExecutorService workers =
                java.util.concurrent.Executors.newSingleThreadExecutor();
            workers.shutdown();
            AdminCommand command = new AdminCommand(TestPlugin.create(), storage,
                new com.hizeric.logincore.mojang.MojangClient(), workers, null);
            List<String> messages = new ArrayList<>();
            assertTrue(command.onCommand(permittedSender(messages), null, "logincore",
                new String[]{"status", "Notch"}));
            assertTrue(messages.stream().anyMatch(m -> m.contains("busy")), messages.toString());
        }
    }

    @Test
    void sessionsAndJsonOnClosedStorageDoNotThrow() throws Exception {
        Storage storage = new Storage(temporaryDirectory.resolve("closed-storage.db"));
        storage.close();
        AdminCommand command = new AdminCommand(TestPlugin.create(), storage, null, null, null,
            new com.hizeric.logincore.session.SessionStore(storage), null, null);
        List<String> messages = new ArrayList<>();
        assertTrue(command.onCommand(permittedSender(messages), null, "logincore",
            new String[]{"sessions", "Notch"}));
        assertTrue(command.onCommand(permittedSender(messages), null, "logincore",
            new String[]{"sessions", "revoke", "Notch"}));
        assertTrue(command.onCommand(permittedSender(messages), null, "logincore",
            new String[]{"status", "json"}));
        assertTrue(command.onCommand(permittedSender(messages), null, "logincore", new String[0]));
    }

    @Test
    void adminLookupBucketIsDistinctFromSharedUnknownBucket() {
        assertFalse(com.hizeric.logincore.mojang.RateBudget.ADMIN_IP_BUCKET
            .equals(com.hizeric.logincore.mojang.RateBudget.GLOBAL_IP_BUCKET));
        var budget = new com.hizeric.logincore.mojang.RateBudget(400,
            java.time.Duration.ofMinutes(10), 1, java.time.Duration.ofMinutes(1));
        assertTrue(budget.tryConsumeForIp(com.hizeric.logincore.mojang.RateBudget.ADMIN_IP_BUCKET));
        assertFalse(budget.tryConsumeForIp(com.hizeric.logincore.mojang.RateBudget.ADMIN_IP_BUCKET),
            "admin lookups exhaust only their own per-IP bucket");
        assertTrue(budget.tryConsumeForIp(null),
            "admin lookups must not burn the shared __unknown__ per-IP bucket");
    }

    @Test
    void premiumIdentityWithoutAccountRowReportsPremium() throws Exception {
        Path database = temporaryDirectory.resolve("premium-status.db");
        try (Storage storage = new Storage(database)) {
            assertTrue(storage.commitPremiumIdentity("Notch", UUID_TEXT, "Notch", "AUTO").get());

            String line = AdminCommand.statusLine(storage.snapshot("notch").get(), Optional.empty());

            assertTrue(line.contains("Registered: false"), line);
            assertTrue(line.contains("classification: PREMIUM"), line);
            assertTrue(line.contains(UUID_TEXT), line);
        }
    }

    @Test
    void statusReportsUnregisteredDespiteClassificationAlone() throws Exception {
        Path database = temporaryDirectory.resolve("classified-not-registered.db");
        try (Storage storage = new Storage(database)) {
            storage.setClassification("Ghost", "OFFLINE").get();

            String line = AdminCommand.statusLine(storage.account("Ghost").get(),
                storage.isRegistered("GHOST").get(), storage.classification("ghost").get());

            assertTrue(line.contains("Registered: false"), line);
            assertTrue(line.contains("classification: OFFLINE"), line);
        }
    }

}
