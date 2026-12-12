package com.hizeric.logincore.command;

import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.handshake.NoOpPremiumSupport;
import com.hizeric.logincore.handshake.PremiumSupport;
import com.hizeric.logincore.handshake.VerifiedLoginRelease;
import com.hizeric.logincore.storage.Storage;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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
        assertEquals(List.of("status", "sessions", "reload"),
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
