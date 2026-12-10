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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.logging.Level;

public final class ChangepasswordCommand implements CommandExecutor, TabCompleter {

    private static final int MAX_FAILURES = 5;
    private static final Duration WINDOW = Duration.ofSeconds(60);
    private static final int FAILURES_SWEEP_THRESHOLD = 128;

    private final JavaPlugin plugin;
    private final RateBudget rateBudget;
    private final Executor workers;
    private final Storage storage;
    private final AuthState authState;
    private final Consumer<Runnable> onMain;
    private final MiniMessage miniMessage = MiniMessage.miniMessage();
    private final ConcurrentMap<String, Failures> failures = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Failures> ipFailures = new ConcurrentHashMap<>();

    /** Test seam: runs main-thread callbacks inline; production wiring passes a scheduling seam. */
    public ChangepasswordCommand(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                                 RateBudget rateBudget) {
        this(plugin, workers, storage, authState, rateBudget, Runnable::run);
    }

    public ChangepasswordCommand(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                                 RateBudget rateBudget, Consumer<Runnable> onMain) {
        this.plugin = plugin;
        this.workers = workers;
        this.storage = storage;
        this.authState = authState;
        this.rateBudget = rateBudget;
        this.onMain = onMain;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            message(sender, "<red>Players only.");
            return true;
        }
        if (args.length != 2) {
            message(sender, "<yellow>Usage: /changepassword <old> <new>");
            return true;
        }
        if (InputSanitizer.hasControlChars(args[0]) || InputSanitizer.hasControlChars(args[1])) {
            message(sender, "<red>Invalid password.");
            return true;
        }
        if (!PasswordPolicy.valid(args[1])) {
            message(sender, "<red>Password must be between 6 and 72 bytes.");
            return true;
        }
        if (args[0].equals(args[1])) {
            message(sender, "<red>New password must be different from your current password.");
            return true;
        }
        if (!authState.isAuthenticated(player.getUniqueId())) {
            message(sender, "<red>Log in first: /login or /register.");
            return true;
        }
        String ip = remoteIp(player);
        if (!rateBudget.tryAcquireBoth(ip)) {
            message(sender, LoginCommand.THROTTLED);
            return true;
        }
        try {
            workers.execute(() -> changePassword(sender, player, ip, args[0], args[1]));
        } catch (RejectedExecutionException ex) {
            // Pool is shutting down: keep the failure user-facing instead of throwing on the command thread.
            message(sender, LoginCommand.SERVER_BUSY);
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return List.of();
    }

    private void changePassword(CommandSender sender, Player player, String ip,
                                String oldPassword, String newPassword) {
        String name = player.getName();
        try {
            if ("PREMIUM".equalsIgnoreCase(storage.classification(name).get().orElse(null))) {
                onMain.accept(() -> message(sender, "<red>Premium accounts do not use passwords."));
                return;
            }
            if (!authState.isAuthenticated(player.getUniqueId())) {
                onMain.accept(() -> message(sender, "<red>Log in first: /login or /register."));
                return;
            }
            if (storage.changePassword(name, oldPassword, newPassword).get()) {
                failures.remove(normalize(name));
                // Deliberately keep ipFailures: one success must not reset counts shared by
                // every user behind the same NAT/proxy IP.
                onMain.accept(() -> message(sender, "<green>Your password changed."));
            } else if (tooManyFailures(normalize(name), ip)) {
                onMain.accept(() -> player.kick(miniMessage.deserialize(
                    "<red>Too many failed password-change attempts. Reconnect and try again.")));
            } else {
                onMain.accept(() -> message(sender, "<red>Current password is incorrect."));
            }
        } catch (Exception ex) {
            if (plugin != null) {
                plugin.getLogger().log(Level.WARNING, "Password change failed for " + name, ex);
            }
            onMain.accept(() -> message(sender, "<red>Password change failed. Please try again."));
        }
    }

    /** Wrong old passwords count per name and per IP; either budget reaching five locks the caller out. */
    private boolean tooManyFailures(String name, String ip) {
        Instant now = Instant.now();
        evictExpiredFailures(now);
        int nameCount = failures.compute(name, (key, previous) -> extend(previous, now)).count();
        int ipCount = ipFailures.compute(ip, (key, previous) -> extend(previous, now)).count();
        return nameCount >= MAX_FAILURES || ipCount >= MAX_FAILURES;
    }

    /** Bound both failure maps without a scheduler: sweep expired windows once they grow large. */
    private void evictExpiredFailures(Instant now) {
        if (failures.size() > FAILURES_SWEEP_THRESHOLD) {
            failures.entrySet().removeIf(entry -> !entry.getValue().firstAt().plus(WINDOW).isAfter(now));
        }
        if (ipFailures.size() > FAILURES_SWEEP_THRESHOLD) {
            ipFailures.entrySet().removeIf(entry -> !entry.getValue().firstAt().plus(WINDOW).isAfter(now));
        }
    }

    private static Failures extend(Failures previous, Instant now) {
        if (previous == null || !previous.firstAt().plus(WINDOW).isAfter(now)) {
            return new Failures(1, now);
        }
        return new Failures(previous.count() + 1, previous.firstAt());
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

    private void message(CommandSender sender, String text) {
        sender.sendMessage(miniMessage.deserialize(text));
    }

    private record Failures(int count, Instant firstAt) {
    }
}
