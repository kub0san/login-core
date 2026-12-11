package com.hizeric.logincore.command;

import com.hizeric.logincore.handshake.LoginMetrics;
import com.hizeric.logincore.mojang.MojangClient;
import com.hizeric.logincore.session.SessionStore;
import com.hizeric.logincore.storage.Storage;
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

    private static final List<String> ROOT_ARGUMENTS = List.of("status", "sessions");
    private static final String SERVER_BUSY = ChatColor.RED + "Server is busy. Please try again.";

    private final JavaPlugin plugin;
    private final Storage storage;
    private final MojangClient mojang;
    private final ExecutorService workers;
    private final LoginMetrics loginMetrics;
    private final SessionStore sessions;

    public AdminCommand(JavaPlugin plugin, Storage storage, MojangClient mojang,
                        ExecutorService workers, LoginMetrics loginMetrics) {
        this(plugin, storage, mojang, workers, loginMetrics, null);
    }

    public AdminCommand(JavaPlugin plugin, Storage storage, MojangClient mojang,
                        ExecutorService workers, LoginMetrics loginMetrics, SessionStore sessions) {
        this.plugin = plugin;
        this.storage = storage;
        this.mojang = mojang;
        this.workers = workers;
        this.loginMetrics = loginMetrics;
        this.sessions = sessions;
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
        if (args.length == 0 || "status".equalsIgnoreCase(args[0])) {
            if (args.length <= 1) {
                showSummary(sender);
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
                case "status" -> matching(knownPlayerNames(), args[1]);
                case "sessions" -> {
                    List<String> candidates = new ArrayList<>(knownPlayerNames());
                    candidates.add("revoke");
                    yield matching(candidates, args[1]);
                }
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
        sender.sendMessage(ChatColor.GOLD + "login-core mode: " + plugin.getConfig().getString("mode"));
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
        CompletableFuture<Boolean> registered = storage.isRegistered(name);
        CompletableFuture<Optional<String>> classification = storage.classification(name);
        CompletableFuture<Storage.AccountState> account = storage.account(name);
        try {
            Executor executor = workers;
            // A renamed premium name has no link of its own; resolve its UUID to surface the stale link.
            // shortcut: without a Mojang client (tests/offline builds) skip the UUID lookup instead of NPE.
            CompletableFuture<Optional<Storage.Link>> uuidLink = mojang == null
                ? CompletableFuture.completedFuture(Optional.empty())
                : CompletableFuture.supplyAsync(() -> mojang.lookupName(name).mojangUuid(), executor)
                    .thenCompose(uuid -> uuid == null
                        ? CompletableFuture.completedFuture(Optional.empty())
                        : storage.linkByUuid(uuid.toString()));
            CompletableFuture.allOf(account, registered, classification, uuidLink)
                .thenApplyAsync(ignored -> statusLine(account.join(), registered.join(), classification.join(),
                    uuidLink.join()), executor)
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
                sender.sendMessage(ChatColor.GREEN + "Revoked " + revoked
                    + " session(s) for " + name + ".");
            }));
    }

    /** Read-only status text; classification is reported, never written here. */
    static String statusLine(Storage.AccountState account, boolean registered, Optional<String> classification) {
        return statusLine(account, registered, classification, Optional.empty());
    }

    /** Read-only status text; a UUID linked under another name is shown, never rewritten. */
    static String statusLine(Storage.AccountState account, boolean registered, Optional<String> classification,
                             Optional<Storage.Link> uuidLink) {
        String link = account.link().map(value -> value.mojangUuid() + " (" + value.source() + ")").orElse("none");
        String conflict = uuidLink.filter(value -> account.link().isEmpty())
            .map(value -> ", linked-name: " + value.name()).orElse("");
        return "Registered: " + registered + ", link: " + link + conflict
            + ", classification: " + classification.orElse("UNCLASSIFIED");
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

    private void usage(CommandSender sender) {
        sender.sendMessage(ChatColor.YELLOW + "/logincore status [name]");
        sender.sendMessage(ChatColor.YELLOW + "/logincore sessions <name>");
        sender.sendMessage(ChatColor.YELLOW + "/logincore sessions revoke <name>");
    }
}
