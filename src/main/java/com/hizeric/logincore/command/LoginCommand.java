package com.hizeric.logincore.command;

import com.hizeric.logincore.mojang.RateBudget;
import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.storage.Storage;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.logging.Level;

public final class LoginCommand implements CommandExecutor, TabCompleter {

    private static final int MAX_FAILURES = 5;
    private static final Duration WINDOW = Duration.ofSeconds(60);
    private static final int FAILURES_SWEEP_THRESHOLD = 128;
    static final String THROTTLED = "<red>Too many attempts. Please wait a moment.";
    static final String SERVER_BUSY = "<red>Server is busy. Please try again.";
    static final String LOGIN_FAILED = "<red>Login failed. Please try again.";

    private final RateBudget rateBudget;
    private final JavaPlugin plugin;
    private final Executor workers;
    private final Storage storage;
    private final AuthState authState;
    private final Predicate<Player> onPasswordLogin;
    private final Consumer<Runnable> onMain;
    private final MiniMessage miniMessage = MiniMessage.miniMessage();
    private final ConcurrentMap<String, Failures> failures = new ConcurrentHashMap<>();
    /** One password login per player at a time; cleared on main after the outcome is applied. */
    private final Set<UUID> inFlight = ConcurrentHashMap.newKeySet();

    /** Test seam: runs main-thread callbacks inline; production wiring passes a scheduling seam. */
    public LoginCommand(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                        Predicate<Player> onPasswordLogin, RateBudget rateBudget) {
        this(plugin, workers, storage, authState, onPasswordLogin, rateBudget, Runnable::run);
    }

    public LoginCommand(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                        Predicate<Player> onPasswordLogin, RateBudget rateBudget,
                        Consumer<Runnable> onMain) {
        this.plugin = plugin;
        this.workers = workers;
        this.storage = storage;
        this.authState = authState;
        this.onPasswordLogin = onPasswordLogin;
        this.rateBudget = rateBudget;
        this.onMain = onMain;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            message(sender, "<red>Players only.");
            return true;
        }
        if (authState.isAuthenticated(player.getUniqueId())) {
            message(sender, "<green>You are already logged in.");
            return true;
        }
        UUID playerId = player.getUniqueId();
        boolean tracked = playerId != null;
        if (tracked && !inFlight.add(playerId)) {
            message(sender, "<yellow>Login already in progress.");
            return true;
        }
        if (args.length != 1) {
            if (tracked) inFlight.remove(playerId);
            message(sender, "<yellow>Usage: /login <password>");
            return true;
        }
        if (InputSanitizer.hasControlChars(args[0])) {
            if (tracked) inFlight.remove(playerId);
            message(sender, "<red>Invalid password.");
            return true;
        }
        // Consume before scheduling work so a rotated username cannot bypass the IP budget.
        // Atomic: a rejection on either budget spends neither token.
        if (!rateBudget.tryAcquireBoth(remoteIp(player))) {
            if (tracked) inFlight.remove(playerId);
            message(sender, THROTTLED);
            return true;
        }
        try {
            workers.execute(() -> login(sender, player, playerId, normalize(player.getName()), args[0]));
        } catch (RejectedExecutionException ex) {
            if (tracked) inFlight.remove(playerId);
            // Pool is shutting down: keep the failure user-facing instead of throwing on the command thread.
            message(sender, SERVER_BUSY);
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return List.of();
    }

    private void login(CommandSender sender, Player player, UUID playerId, String name, String password) {
        try {
            if ("PREMIUM".equalsIgnoreCase(storage.classification(name).get().orElse(null))) {
                onMain.accept(() -> message(sender, "<red>Premium accounts do not use passwords."));
                return;
            }
            if (storage.verifyPassword(name, password).get()) {
                // The hook may commit an identity and hash a password; run it off main, then use
                // its result in the main callback. Persist the logged-in flag only after it grants,
                // so a rejected or throwing hook never leaves the row flagged.
                boolean granted;
                try {
                    granted = onPasswordLogin.test(player);
                } catch (Throwable ex) {
                    if (ex instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                    plugin.getLogger().log(Level.WARNING, "Password login hook failed for " + name, ex);
                    onMain.accept(() -> message(sender, LOGIN_FAILED));
                    return;
                }
                if (!granted || !player.isOnline()) {
                    return;
                }
                storage.setLoggedIn(name).get();
                onMain.accept(() -> {
                    if (!player.isOnline()) {
                        return;
                    }
                    failures.remove(name);
                    authState.authenticate(player.getUniqueId());
                    message(sender, "<green>You are now logged in.");
                });
                return;
            }
            evictExpiredFailures();
            Failures updated = failures.compute(name, (key, previous) -> {
                Instant now = Instant.now();
                if (previous == null || !previous.firstAt().plus(WINDOW).isAfter(now)) {
                    return new Failures(1, now);
                }
                return new Failures(previous.count() + 1, previous.firstAt());
            });
            if (updated.count() >= MAX_FAILURES) {
                onMain.accept(() -> player.kick(miniMessage.deserialize(
                    "<red>Too many failed login attempts. Reconnect and try again.")));
            } else {
                int remaining = Math.max(0, MAX_FAILURES - updated.count());
                onMain.accept(() -> message(sender, "<red>Incorrect password. " + remaining + " attempts remaining."));
            }
        } catch (Exception ex) {
            plugin.getLogger().log(Level.WARNING, "Login failed for " + name, ex);
            onMain.accept(() -> message(sender, LOGIN_FAILED));
        } finally {
            // Queued after any outcome callback above, so the guard lifts only once
            // the main thread has applied (or dropped) that outcome.
            if (playerId != null) {
                onMain.accept(() -> inFlight.remove(playerId));
            }
        }
    }

    /** Bound the failure map without a scheduler: sweep expired windows once it grows large. */
    private void evictExpiredFailures() {
        if (failures.size() > FAILURES_SWEEP_THRESHOLD) {
            Instant now = Instant.now();
            failures.entrySet().removeIf(entry -> !entry.getValue().firstAt().plus(WINDOW).isAfter(now));
        }
    }

    private void message(CommandSender sender, String text) {
        sender.sendMessage(miniMessage.deserialize(text));
    }

    private static String remoteIp(Player player) {
        InetSocketAddress address = player.getAddress();
        if (address == null) {
            return RateBudget.GLOBAL_IP_BUCKET;
        }
        InetAddress inet = address.getAddress();
        return RateBudget.normalizeIp(inet == null ? address.getHostString() : inet.getHostAddress());
    }

    private static String normalize(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    private record Failures(int count, Instant firstAt) {
    }
}
