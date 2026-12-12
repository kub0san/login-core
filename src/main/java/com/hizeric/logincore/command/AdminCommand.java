package com.hizeric.logincore.command;

import com.hizeric.logincore.LoginCore;
import com.hizeric.logincore.config.Settings;
import com.hizeric.logincore.handshake.LoginMetrics;
import com.hizeric.logincore.handshake.PremiumSupport;
import com.hizeric.logincore.mojang.MojangClient;
import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.session.SessionStore;
import com.hizeric.logincore.storage.Storage;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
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

public final class AdminCommand implements CommandExecutor, TabCompleter {

    private static final List<String> ROOT_ARGUMENTS = List.of("status", "sessions", "reload", "reset");
    private static final String SERVER_BUSY = ChatColor.RED + "Server is busy. Please try again.";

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
            sender.sendMessage(ChatColor.RED + "You do not have permission to use this command.");
            return true;
        }
        if (args.length >= 1 && "sessions".equalsIgnoreCase(args[0])) {
            if (args.length == 2) {
                if (!InputSanitizer.validName(args[1])) {
                    sender.sendMessage(ChatColor.RED + "Invalid player name.");
                    return true;
                }
                listSessions(sender, args[1]);
            } else if (args.length == 3 && "revoke".equalsIgnoreCase(args[1])) {
                if (!InputSanitizer.validName(args[2])) {
                    sender.sendMessage(ChatColor.RED + "Invalid player name.");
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
                    sender.sendMessage(ChatColor.RED + "Invalid player name.");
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
                    sender.sendMessage(ChatColor.RED + "Invalid player name.");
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
            return;
        }
        sender.sendMessage(ChatColor.GOLD + "login-core mode: " + settingsSnapshot().mode());
        sender.sendMessage(ChatColor.GRAY + "PacketEvents available: " + packetEventsAvailable());
        if (storage == null) {
            sender.sendMessage(ChatColor.RED + "Storage is unavailable.");
            return;
        }
        storage.summary().whenComplete((summary, error) -> onMain(sender, () -> {
            if (error != null) {
                reportError(sender, error);
                return;
            }
            MojangClient.Metrics lookups = mojang == null
                ? new MojangClient.Metrics(0, 0, 0, 0) : mojang.metrics();
            LoginMetrics.Snapshot handshakes = loginMetrics == null
                ? new LoginMetrics.Snapshot(0, 0, 0) : loginMetrics.snapshot();
            sender.sendMessage(ChatColor.GRAY + "Links: " + summary.links());
            sender.sendMessage(ChatColor.GRAY + "Lookups: " + lookups.lookupCalls() + ", cache hits: "
                + lookups.cacheHits() + ", HTTP requests: " + lookups.httpRequests() + ", HTTP 429s: "
                + lookups.rateLimitedResponses());
            sender.sendMessage(ChatColor.GRAY + "Premium verifications: " + handshakes.verified()
                + ", failed: " + handshakes.failed() + ", throttled: " + handshakes.throttled());
        }));
    }

    private void showPlayerStatus(CommandSender sender, String name) {
        if (storage == null) {
            sender.sendMessage(ChatColor.RED + "Storage is unavailable.");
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
                : CompletableFuture.supplyAsync(() -> mojang.lookupName(name).mojangUuid(), executor)
                    .thenCompose(uuid -> uuid == null
                        ? CompletableFuture.completedFuture(Optional.empty())
                        : storage.linkByUuid(uuid.toString()));
            CompletableFuture.allOf(snapshot, uuidLink)
                .thenApplyAsync(ignored -> statusLine(snapshot.join(), uuidLink.join()), executor)
                .whenComplete((result, error) -> onMain(sender, () -> {
                    if (error != null) {
                        reportError(sender, error);
                    } else {
                        sender.sendMessage(ChatColor.GOLD + name + ChatColor.GRAY + " — " + result);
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
            sender.sendMessage(ChatColor.RED + "Sessions are unavailable.");
            return;
        }
        String nameLower = name.toLowerCase(Locale.ROOT);
        sessions.listLive(nameLower, System.currentTimeMillis())
            .whenComplete((live, error) -> onMain(sender, () -> {
                if (error != null) {
                    reportError(sender, error);
                    return;
                }
                if (live.isEmpty()) {
                    sender.sendMessage(ChatColor.GRAY + "No live sessions for " + name + ".");
                    return;
                }
                sender.sendMessage(ChatColor.GOLD + "Live sessions for " + name + ":");
                for (SessionStore.LiveSession session : live) {
                    sender.sendMessage(ChatColor.GRAY + " #" + session.id()
                        + " ip_key=" + session.ipKey() + " ip_match=" + session.ipMatch()
                        + " last_seen=" + java.time.Instant.ofEpochMilli(session.lastSeenAt())
                        + " expires=" + java.time.Instant.ofEpochMilli(session.expiresAt()));
                }
            }));
    }

    private void revokeSessions(CommandSender sender, String name) {
        if (sessions == null) {
            sender.sendMessage(ChatColor.RED + "Sessions are unavailable.");
            return;
        }
        String nameLower = name.toLowerCase(Locale.ROOT);
        sessions.revokeAll(nameLower, "ADMIN_REVOKE", System.currentTimeMillis())
            .whenComplete((revoked, error) -> onMain(sender, () -> {
                if (error != null) {
                    reportError(sender, error);
                    return;
                }
                audit(sender, "sessions.revoke", name, "success");
                sender.sendMessage(ChatColor.GREEN + "Revoked " + revoked
                    + " session(s) for " + name + ".");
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
            sender.sendMessage(ChatColor.RED + "Storage is unavailable.");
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
                sender.sendMessage(ChatColor.RED + "No account found for " + name + ".");
                return;
            }
            audit(sender, "reset", name, "success");
            String nameLower = name.toLowerCase(Locale.ROOT);
            if (sessions != null) {
                // Idempotent: the storage transaction already revoked live sessions.
                sessions.revokeAll(nameLower, "ADMIN_RESET", System.currentTimeMillis());
            }
            sender.sendMessage(ChatColor.GREEN + "Account reset for " + name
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
            plugin.getLogger().warning("Admin command failed: " + cause.getMessage());
        }
        sender.sendMessage(ChatColor.RED + "Operation failed. Check server logs for details.");
    }

    /** Reloadable keys swap atomically; restart-only changes refuse the whole reload. */
    private void reload(CommandSender sender) {
        if (!(plugin instanceof LoginCore core)) {
            sender.sendMessage(ChatColor.RED + "Reload is unavailable.");
            return;
        }
        LoginCore.ReloadOutcome outcome = core.reloadSettings();
        if (outcome.swapped()) {
            audit(sender, "reload", "-", "success");
            sender.sendMessage(ChatColor.GREEN + "login-core configuration reloaded.");
        } else if (!outcome.restartOnlyChanged().isEmpty()) {
            audit(sender, "reload", "-", "refused-restart-only");
            sender.sendMessage(ChatColor.RED + "Reload refused: restart required for: "
                + String.join(", ", outcome.restartOnlyChanged()));
        } else {
            audit(sender, "reload", "-", "refused-invalid");
            sender.sendMessage(ChatColor.RED + "Reload refused: " + outcome.error());
        }
    }

    /** Single-line JSON status (counts only — no names, IPs or tokens). Read-only, not audited. */
    private void showStatusJson(CommandSender sender) {
        if (storage == null) {
            sender.sendMessage("{\"error\":\"storage unavailable\"}");
            return;
        }
        CompletableFuture<Integer> accounts = storage.accountCount();
        CompletableFuture<Integer> liveSessions = sessions == null
            ? CompletableFuture.completedFuture(0)
            : sessions.countLive(System.currentTimeMillis());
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
        sender.sendMessage(ChatColor.YELLOW + "/logincore status [name]");
        sender.sendMessage(ChatColor.YELLOW + "/logincore status json");
        sender.sendMessage(ChatColor.YELLOW + "/logincore sessions <name>");
        sender.sendMessage(ChatColor.YELLOW + "/logincore sessions revoke <name>");
        sender.sendMessage(ChatColor.YELLOW + "/logincore reload");
        sender.sendMessage(ChatColor.YELLOW + "/logincore reset <name>");
    }
}
