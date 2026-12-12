package com.hizeric.logincore.command;

import com.hizeric.logincore.auth.AuthService;
import com.hizeric.logincore.config.Settings;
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

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;

public final class ChangepasswordCommand implements CommandExecutor, TabCompleter {

    private volatile Supplier<Settings> settingsSupplier = Settings::defaults;

    /** Live settings source (production wiring points this at the plugin's volatile snapshot). */
    public void setSettingsSupplier(Supplier<Settings> supplier) {
        if (supplier != null) {
            this.settingsSupplier = supplier;
            ipFailures.setThresholdsSupplier(() -> settings().login());
        }
    }

    private Settings settings() {
        Settings current = settingsSupplier.get();
        return current != null ? current : Settings.defaults();
    }

    private final JavaPlugin plugin;
    private final RateBudget rateBudget;
    private final Executor workers;
    private final Storage storage;
    private final AuthState authState;
    private final Consumer<Runnable> onMain;
    private final MiniMessage miniMessage = MiniMessage.miniMessage();
    private final FailureTracker failures;
    private final FailureTracker ipFailures = new FailureTracker();
    /** One password change per player at a time (#37, mirrors ClaimCommand). */
    private final Set<UUID> inFlight = ConcurrentHashMap.newKeySet();

    /** Test seam: runs main-thread callbacks inline; production wiring passes a scheduling seam. */
    public ChangepasswordCommand(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                                 RateBudget rateBudget) {
        this(plugin, workers, storage, authState, rateBudget, Runnable::run);
    }

    public ChangepasswordCommand(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                                 RateBudget rateBudget, Consumer<Runnable> onMain) {
        this(plugin, workers, storage, authState, rateBudget, onMain, new FailureTracker());
    }

    public ChangepasswordCommand(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                                 RateBudget rateBudget, Consumer<Runnable> onMain, FailureTracker failures) {
        this.plugin = plugin;
        this.workers = workers;
        this.storage = storage;
        this.authState = authState;
        this.rateBudget = rateBudget;
        this.onMain = onMain;
        this.failures = failures;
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
        Settings.PasswordSettings policy = settings().passwords();
        if (!PasswordPolicy.valid(args[1], policy)) {
            int bytes = args[1].getBytes(StandardCharsets.UTF_8).length;
            message(sender, bytes < policy.minLength() || bytes > policy.maxLength()
                ? PasswordPolicy.lengthMessage(policy) : "<red>That password is not allowed.");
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
        // Single-flight guard (#37, mirrors ClaimCommand): placed after the cheap
        // validations above so their messages keep precedence, before any budget burn.
        UUID playerId = player.getUniqueId();
        if (playerId != null && !inFlight.add(playerId)) {
            message(sender, "<yellow>Password change already in progress.");
            return true;
        }
        String ip = AuthService.remoteIp(player);
        if (!rateBudget.tryAcquireBoth(ip)) {
            if (playerId != null) inFlight.remove(playerId);
            message(sender, LoginCommand.THROTTLED);
            return true;
        }
        // Capture name/UUID here (command thread); the worker must not read Bukkit player state.
        String name = player.getName();
        try {
            workers.execute(() -> changePassword(sender, player, playerId, name, ip, args[0], args[1]));
        } catch (RejectedExecutionException ex) {
            if (playerId != null) inFlight.remove(playerId);
            // Pool is shutting down: keep the failure user-facing instead of throwing on the command thread.
            message(sender, LoginCommand.SERVER_BUSY);
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return List.of();
    }

    private void changePassword(CommandSender sender, Player player, UUID playerId, String name, String ip,
                                String oldPassword, String newPassword) {
        try {
            if ("PREMIUM".equalsIgnoreCase(await(storage.classification(name)).orElse(null))) {
                onMain.accept(() -> message(sender, "<red>Premium accounts do not use passwords."));
                return;
            }
            if (!authState.isAuthenticated(playerId)) {
                onMain.accept(() -> message(sender, "<red>Log in first: /login or /register."));
                return;
            }
            // A name (or IP) that already exhausted its failure budget stays locked out,
            // even from a fresh IP / with the correct old password, until the window lapses.
            if (failures.isLocked(normalize(name)) || ipFailures.isLocked(ip)) {
                onMain.accept(() -> player.kick(miniMessage.deserialize(
                    "<red>Too many failed password-change attempts. Reconnect and try again.")));
                return;
            }
            if (await(storage.changePassword(name, oldPassword, newPassword))) {
                failures.reset(normalize(name));
                // Deliberately keep ipFailures: one success must not reset counts shared by
                // every user behind the same NAT/proxy IP.
                onMain.accept(() -> message(sender, "<green>Your password changed."));
            } else if (tooManyFailures(normalize(name), ip)) {
                onMain.accept(() -> player.kick(miniMessage.deserialize(
                    "<red>Too many failed password-change attempts. Reconnect and try again.")));
            } else {
                onMain.accept(() -> message(sender, "<red>Current password is incorrect."));
            }
        } catch (TimeoutException ex) {
            if (plugin != null) {
                plugin.getLogger().log(Level.WARNING, "Password change timed out for " + name, ex);
            }
            onMain.accept(() -> message(sender, LoginCommand.SERVER_BUSY));
        } catch (Exception ex) {
            if (plugin != null) {
                plugin.getLogger().log(Level.WARNING, "Password change failed for " + name, ex);
            }
            onMain.accept(() -> message(sender, "<red>Password change failed. Please try again."));
        } finally {
            if (playerId != null) {
                onMain.accept(() -> inFlight.remove(playerId));
            }
        }
    }

    /**
     * Bounded wait on a storage future. On timeout/interrupt the future is cancelled so a
     * still-queued write is skipped by Storage instead of landing after the user was already
     * told this attempt failed (#12).
     */
    private <T> T await(CompletableFuture<T> future)
            throws ExecutionException, InterruptedException, TimeoutException {
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (TimeoutException | InterruptedException ex) {
            future.cancel(true);
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw ex;
        }
    }

    /** Wrong old passwords count per name and per IP; either budget reaching the limit locks out. */
    private boolean tooManyFailures(String name, String ip) {
        int nameCount = failures.recordFailure(name);
        int ipCount = ipFailures.recordFailure(ip);
        int limit = settings().login().maxFailures();
        return nameCount >= limit || ipCount >= limit;
    }

    private static String normalize(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    private void message(CommandSender sender, String text) {
        sender.sendMessage(miniMessage.deserialize(text));
    }
}
