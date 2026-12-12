package com.hizeric.logincore.command;

import com.hizeric.logincore.LoginCore;
import com.hizeric.logincore.config.Settings;
import com.hizeric.logincore.handshake.LoginMetrics;
import com.hizeric.logincore.handshake.PremiumSupport;
import com.hizeric.logincore.mojang.MojangClient;
import com.hizeric.logincore.mojang.RateBudget;
import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.session.SessionStore;
import com.hizeric.logincore.storage.Storage;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.logging.Level;

public final class AdminCommand implements CommandExecutor, TabCompleter {

    private static final List<String> ROOT_ARGUMENTS = List.of("status", "sessions", "reload", "reset");
    private static final MiniMessage MINI_MESSAGE = MiniMessage.miniMessage();
    private static final Component SERVER_BUSY =
        MINI_MESSAGE.deserialize("<red>Server is busy. Please try again.");

    private void message(CommandSender sender, String miniMessageText) {
        sender.sendMessage(MINI_MESSAGE.deserialize(miniMessageText));
    }

    private static String escape(String value) {
        return InputSanitizer.escapeMiniMessage(value);
    }

    private final JavaPlugin plugin;
    private final Storage storage;
    private final MojangClient mojang;
    private final ExecutorService workers;
    private final LoginMetrics loginMetrics;
    private final SessionStore sessions;
    private final PremiumSupport premiumSupport;
    private final AuthState authState;

    public AdminCommand(JavaPlugin plugin, Storage storage, MojangClient mojang,
                        ExecutorService workers, LoginMetrics loginMetrics) {
        this(plugin, storage, mojang, workers, loginMetrics, null);
    }

    public AdminCommand(JavaPlugin plugin, Storage storage, MojangClient mojang,
                        ExecutorService workers, LoginMetrics loginMetrics, SessionStore sessions) {
        this(plugin, storage, mojang, workers, loginMetrics, sessions, null);
    }

    public AdminCommand(JavaPlugin plugin, Storage storage, MojangClient mojang,
                        ExecutorService workers, LoginMetrics loginMetrics, SessionStore sessions,
                        PremiumSupport premiumSupport) {
        this(plugin, storage, mojang, workers, loginMetrics, sessions, premiumSupport, null);
    }

    public AdminCommand(JavaPlugin plugin, Storage storage, MojangClient mojang,
                        ExecutorService workers, LoginMetrics loginMetrics, SessionStore sessions,
                        PremiumSupport premiumSupport, AuthState authState) {
        this.plugin = plugin;
        this.storage = storage;
        this.mojang = mojang;
        this.workers = workers;
        this.loginMetrics = loginMetrics;
        this.sessions = sessions;
        this.premiumSupport = premiumSupport;
        this.authState = authState;
    }

    private boolean packetEventsAvailable() {
        return premiumSupport != null && premiumSupport.available();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("logincore.admin")) {
            message(sender, "<red>You do not have permission to use this command.");
            return true;
        }
        if (args.length >= 1 && "sessions".equalsIgnoreCase(args[0])) {
            if (args.length == 2) {
                if (!InputSanitizer.validName(args[1])) {
                    message(sender, "<red>Invalid player name.");
                    return true;
                }
                listSessions(sender, args[1]);
            } else if (args.length == 3 && "revoke".equalsIgnoreCase(args[1])) {
                if (!InputSanitizer.validName(args[2])) {
                    message(sender, "<red>Invalid player name.");
                    return true;
                }
                revokeSessions(sender, args[2]);
            } else {
                usage(sender);
            }
            return true;
        }
        if (args.length == 1 && "reload".equalsIgnoreCase(args[0])) {
            reload(sender);
            return true;
        }
        if (args.length >= 1 && "reset".equalsIgnoreCase(args[0])) {
            if (args.length == 2) {
                if (!InputSanitizer.validName(args[1])) {
                    message(sender, "<red>Invalid player name.");
                    return true;
                }
                resetAccount(sender, args[1]);
            } else {
                usage(sender);
            }
            return true;
        }
        if (args.length == 0 || "status".equalsIgnoreCase(args[0])) {
            if (args.length <= 1) {
                showSummary(sender);
            } else if (args.length == 2 && "json".equalsIgnoreCase(args[1])) {
                showStatusJson(sender);
            } else if (args.length == 2) {
                if (!InputSanitizer.validName(args[1])) {
                    message(sender, "<red>Invalid player name.");
                    return true;
                }
                showPlayerStatus(sender, args[1]);
            } else {
                usage(sender);
            }
            return true;
        }
        usage(sender);
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission("logincore.admin")) {
            return List.of();
        }
        if (args.length == 1) {
            return matching(ROOT_ARGUMENTS, args[0]);
        }
        if (args.length == 2) {
            return switch (args[0].toLowerCase(Locale.ROOT)) {
                case "status" -> {
                    List<String> candidates = new ArrayList<>(knownPlayerNames());
                    candidates.add("json");
                    yield matching(candidates, args[1]);
                }
                case "sessions" -> {
                    List<String> candidates = new ArrayList<>(knownPlayerNames());
                    candidates.add("revoke");
                    yield matching(candidates, args[1]);
                }
                case "reset" -> matching(knownPlayerNames(), args[1]);
                default -> List.of();
            };
        }
        if (args.length == 3 && "sessions".equalsIgnoreCase(args[0])
                && "revoke".equalsIgnoreCase(args[1])) {
            return matching(knownPlayerNames(), args[2]);
        }
        return List.of();
    }

    private List<String> knownPlayerNames() {
        List<String> names = new ArrayList<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            names.add(player.getName());
        }
        return names;
    }

    private List<String> matching(List<String> candidates, String input) {
        String prefix = input.toLowerCase(Locale.ROOT);
        return candidates.stream()
            .filter(candidate -> candidate.toLowerCase(Locale.ROOT).startsWith(prefix))
            .distinct()
            .toList();
    }

    private void showSummary(CommandSender sender) {
        if (plugin == null) {
            message(sender, "<red>login-core is unavailable.");
            return;
        }
        message(sender, "<gold>login-core mode: " + escape(settingsSnapshot().mode()));
        message(sender, "<gray>PacketEvents available: " + packetEventsAvailable());
        if (storage == null) {
            message(sender, "<red>Storage is unavailable.");
            return;
        }
        CompletableFuture<Storage.Summary> summaryFuture;
        try {
            summaryFuture = storage.summary();
        } catch (RejectedExecutionException ex) {
            reportError(sender, ex);
            return;
        }
        summaryFuture.whenComplete((summary, error) -> onMain(sender, () -> {
            if (error != null) {
                reportError(sender, error);
                return;
            }
            message(sender, "<gray>Links: " + summary.links());
            if (mojang == null) {
                message(sender, "<gray>Lookups: unavailable");
            } else {
                MojangClient.Metrics lookups = mojang.metrics();
                message(sender, "<gray>Lookups: " + lookups.lookupCalls() + ", cache hits: "
                    + lookups.cacheHits() + ", HTTP requests: " + lookups.httpRequests() + ", HTTP 429s: "
                    + lookups.rateLimitedResponses());
            }
            if (loginMetrics == null) {
                message(sender, "<gray>Premium verifications: unavailable");
            } else {
                LoginMetrics.Snapshot handshakes = loginMetrics.snapshot();
                message(sender, "<gray>Premium verifications: " + handshakes.verified()
                    + ", failed: " + handshakes.failed() + ", throttled: " + handshakes.throttled());
            }
        }));
    }

    private void showPlayerStatus(CommandSender sender, String name) {
        if (storage == null) {
            message(sender, "<red>Storage is unavailable.");
            return;
        }
        if (workers == null) {
            // Never run the Mojang network lookup on the calling (main) thread.
            sender.sendMessage(SERVER_BUSY);
            return;
        }
        try {
            Executor executor = workers;
            // One queued snapshot for link/registered/classification (#40): separate futures
            // could disagree with each other if a rename landed between them.
            CompletableFuture<Storage.NameSnapshot> snapshot = storage.snapshot(name);
            // A renamed premium name has no link of its own; resolve its UUID to surface the stale link.
            // shortcut: without a Mojang client (tests/offline builds) skip the UUID lookup instead of NPE.
            CompletableFuture<Optional<Storage.Link>> uuidLink = mojang == null
                ? CompletableFuture.completedFuture(Optional.empty())
                : CompletableFuture.supplyAsync(
                    () -> mojang.lookupName(name, RateBudget.ADMIN_IP_BUCKET).mojangUuid(), executor)
                    .thenCompose(uuid -> uuid == null
                        ? CompletableFuture.completedFuture(Optional.empty())
                        : storage.linkByUuid(uuid.toString()));
            CompletableFuture.allOf(snapshot, uuidLink)
                .thenApplyAsync(ignored -> statusLine(snapshot.join(), uuidLink.join()), executor)
                .whenComplete((result, error) -> onMain(sender, () -> {
                    if (error != null) {
                        reportError(sender, error);
                    } else {
                        String note = mojang == null ? ", mojang lookup: unavailable" : "";
                        message(sender, "<gold>" + escape(name) + "<gray> — " + escape(result + note));
                    }
                }));
        } catch (RejectedExecutionException ex) {
            // Pool is shutting down: keep the failure user-facing instead of throwing on the command thread.
            sender.sendMessage(SERVER_BUSY);
        }
    }

    /** Lists live sessions (ids/IP keys/timestamps only — never tokens or hashes). */
    private void listSessions(CommandSender sender, String name) {
        if (sessions == null) {
            message(sender, "<red>Sessions are unavailable.");
            return;
        }
        String nameLower = name.toLowerCase(Locale.ROOT);
        CompletableFuture<List<SessionStore.LiveSession>> liveFuture;
        try {
            liveFuture = sessions.listLive(nameLower, System.currentTimeMillis());
        } catch (RejectedExecutionException ex) {
            reportError(sender, ex);
            return;
        }
        liveFuture.whenComplete((live, error) -> onMain(sender, () -> {
                if (error != null) {
                    reportError(sender, error);
                    return;
                }
                if (live.isEmpty()) {
                    message(sender, "<gray>No live sessions for " + escape(name) + ".");
                    return;
                }
                message(sender, "<gold>Live sessions for " + escape(name) + ":");
                for (SessionStore.LiveSession session : live) {
                    message(sender, "<gray> #" + session.id()
                        + " ip_key=" + escape(session.ipKey()) + " ip_match=" + escape(session.ipMatch())
                        + " last_seen=" + java.time.Instant.ofEpochMilli(session.lastSeenAt())
                        + " expires=" + java.time.Instant.ofEpochMilli(session.expiresAt()));
                }
            }));
    }

    private void revokeSessions(CommandSender sender, String name) {
        if (sessions == null) {
            message(sender, "<red>Sessions are unavailable.");
            return;
        }
        String nameLower = name.toLowerCase(Locale.ROOT);
        CompletableFuture<Integer> revokeFuture;
        try {
            revokeFuture = sessions.revokeAll(nameLower, "ADMIN_REVOKE", System.currentTimeMillis());
        } catch (RejectedExecutionException ex) {
            reportError(sender, ex);
            return;
        }
        revokeFuture.whenComplete((revoked, error) -> onMain(sender, () -> {
                if (error != null) {
                    reportError(sender, error);
                    return;
                }
                audit(sender, "sessions.revoke", name, "success");
                message(sender, "<green>Revoked " + revoked
                    + " session(s) for " + escape(name) + ".");
            }));
    }

    /**
     * Transactional account recovery (#23): storage deletes every row for the name in
     * one transaction; on success the target's sessions are revoked and an online
     * target (squatter or locked owner alike) is logged out and kicked, so nobody
     * stays authenticated against a deleted account.
     */
    private void resetAccount(CommandSender sender, String name) {
        if (storage == null) {
            message(sender, "<red>Storage is unavailable.");
            return;
        }
        CompletableFuture<Storage.ResetResult> reset;
        try {
            reset = storage.resetAccount(name);
        } catch (RejectedExecutionException ex) {
            sender.sendMessage(SERVER_BUSY);
            return;
        }
        reset.whenComplete((result, error) -> onMain(sender, () -> {
            if (error != null) {
                reportError(sender, error);
                return;
            }
            if (result == Storage.ResetResult.NOT_FOUND) {
                audit(sender, "reset", name, "not-found");
                message(sender, "<red>No account found for " + escape(name) + ".");
                return;
            }
            audit(sender, "reset", name, "success");
            String nameLower = name.toLowerCase(Locale.ROOT);
            if (sessions != null) {
                // Idempotent: the storage transaction already revoked live sessions.
                try {
                    sessions.revokeAll(nameLower, "ADMIN_RESET", System.currentTimeMillis());
                } catch (RuntimeException ex) {
                    if (plugin != null) {
                        plugin.getLogger().log(Level.WARNING, "Could not revoke sessions after account reset", ex);
                    }
                }
            }
            message(sender, "<green>Account reset for " + escape(name)
                + ". They can register again.");
            for (Player online : Bukkit.getOnlinePlayers()) {
                if (online.getName().equalsIgnoreCase(name)) {
                    if (authState != null) {
                        authState.logout(online.getUniqueId());
                    }
                    online.kick(Component.text(
                        "Your account was reset by an administrator. Please reconnect and register again."));
                }
            }
        }));
    }

    /** Read-only status text; classification is reported, never written here. */
    static String statusLine(Storage.AccountState account, boolean registered, Optional<String> classification) {
        return statusLine(account, registered, classification, Optional.empty());
    }

    /** Read-only status text; a UUID linked under another name is shown, never rewritten. */
    static String statusLine(Storage.AccountState account, boolean registered, Optional<String> classification,
                             Optional<Storage.Link> uuidLink) {
        return statusLine(new Storage.NameSnapshot(account.link(), registered, classification), uuidLink);
    }

    /** Read-only status text from one snapshot; a UUID linked under another name is shown, never rewritten. */
    static String statusLine(Storage.NameSnapshot snapshot, Optional<Storage.Link> uuidLink) {
        String link = snapshot.link().map(value -> value.mojangUuid() + " (" + value.source() + ")").orElse("none");
        String conflict = uuidLink.filter(value -> snapshot.link().isEmpty())
            .map(value -> ", linked-name: " + value.name()).orElse("");
        return "Registered: " + snapshot.registered() + ", link: " + link + conflict
            + ", classification: " + snapshot.classification().orElse("UNCLASSIFIED");
    }

    private void onMain(CommandSender sender, Runnable action) {
        if (plugin == null || !plugin.isEnabled()) {
            if (plugin != null) {
                plugin.getLogger().fine("Dropping admin status callback: login-core is disabled");
            }
            return;
        }
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (sender instanceof org.bukkit.entity.Player player && !player.isOnline()) {
                return;
            }
            action.run();
        });
    }

    private void reportError(CommandSender sender, Throwable error) {
        Throwable cause = error instanceof CompletionException && error.getCause() != null
            ? error.getCause() : error;
        if (plugin != null) {
            plugin.getLogger().log(Level.WARNING, "Admin command failed", cause);
        }
        message(sender, "<red>Operation failed. Check server logs for details.");
    }

    /** Reloadable keys swap atomically; restart-only changes refuse the whole reload. */
    private void reload(CommandSender sender) {
        if (!(plugin instanceof LoginCore core)) {
            message(sender, "<red>Reload is unavailable.");
            return;
        }
        LoginCore.ReloadOutcome outcome = core.reloadSettings();
        if (outcome.swapped()) {
            audit(sender, "reload", "-", "success");
            message(sender, "<green>login-core configuration reloaded.");
        } else if (!outcome.restartOnlyChanged().isEmpty()) {
            audit(sender, "reload", "-", "refused-restart-only");
            message(sender, "<red>Reload refused: restart required for: "
                + escape(String.join(", ", outcome.restartOnlyChanged())));
        } else {
            audit(sender, "reload", "-", "refused-invalid");
            message(sender, "<red>Reload refused: " + escape(String.valueOf(outcome.error())));
        }
    }

    /** Single-line JSON status (counts only — no names, IPs or tokens). Read-only, not audited. */
    private void showStatusJson(CommandSender sender) {
        if (storage == null) {
            sender.sendMessage("{\"error\":\"storage unavailable\"}");
            return;
        }
        if (sessions == null) {
            sender.sendMessage("{\"error\":\"sessions unavailable\"}");
            return;
        }
        CompletableFuture<Integer> accounts;
        CompletableFuture<Integer> liveSessions;
        try {
            accounts = storage.accountCount();
            liveSessions = sessions.countLive(System.currentTimeMillis());
        } catch (RejectedExecutionException ex) {
            sender.sendMessage("{\"error\":\"status unavailable\"}");
            return;
        }
        accounts.whenComplete((accountCount, accountError) ->
            liveSessions.whenComplete((sessionCount, sessionError) -> onMain(sender, () -> {
                if (accountError != null || sessionError != null) {
                    sender.sendMessage("{\"error\":\"status unavailable\"}");
                    return;
                }
                sender.sendMessage(statusJson(pluginVersion(), settingsSnapshot(),
                    accountCount, sessionCount, onlineCount(), unauthenticatedCount(), packetEventsAvailable()));
            })));
    }

    static String statusJson(String version, Settings settings, int accounts, int liveSessions,
                             int onlinePlayers, int unauthenticated) {
        return statusJson(version, settings, accounts, liveSessions, onlinePlayers, unauthenticated, false);
    }

    static String statusJson(String version, Settings settings, int accounts, int liveSessions,
                             int onlinePlayers, int unauthenticated, boolean packetEventsAvailable) {
        return "{"
            + "\"version\":\"" + version + "\""
            + ",\"schema_version\":" + Storage.currentSchemaVersion()
            + ",\"premium_mode\":\"" + settings.mode() + "\""
            + ",\"packetevents_available\":" + packetEventsAvailable
            + ",\"bedrock_enabled\":" + settings.bedrock().enabled()
            + ",\"bedrock_auth_mode\":\"" + settings.bedrock().authMode() + "\""
            + ",\"session_enabled\":" + settings.session().enabled()
            + ",\"session_mode\":\"" + settings.session().mode() + "\""
            + ",\"accounts\":" + accounts
            + ",\"live_sessions\":" + liveSessions
            + ",\"online_players\":" + onlinePlayers
            + ",\"unauthenticated\":" + unauthenticated
            + "}";
    }

    private String pluginVersion() {
        try {
            String version = plugin.getDescription().getVersion();
            return version == null || version.isBlank() ? "unknown" : version;
        } catch (RuntimeException | LinkageError ex) {
            return "unknown";
        }
    }

    private Settings settingsSnapshot() {
        if (plugin instanceof LoginCore core) {
            return core.getSettings();
        }
        return Settings.defaults();
    }

    private int onlineCount() {
        try {
            return Bukkit.getOnlinePlayers().size();
        } catch (RuntimeException | LinkageError ex) {
            return 0;
        }
    }

    private int unauthenticatedCount() {
        return plugin instanceof LoginCore core ? core.unauthenticatedCount() : 0;
    }

    private void audit(CommandSender sender, String action, String target, String outcome) {
        if (plugin instanceof LoginCore core) {
            core.auditAdmin(actorLabel(sender), action, target, outcome);
        }
    }

    private static String actorLabel(CommandSender sender) {
        if (sender instanceof Player player) {
            return player.getName() + "(" + player.getUniqueId() + ")";
        }
        return "CONSOLE";
    }

    private void usage(CommandSender sender) {
        message(sender, "<yellow>/logincore status [name]");
        message(sender, "<yellow>/logincore status json");
        message(sender, "<yellow>/logincore sessions <name>");
        message(sender, "<yellow>/logincore sessions revoke <name>");
        message(sender, "<yellow>/logincore reload");
        message(sender, "<yellow>/logincore reset <name>");
    }
}
