package com.hizeric.logincore.command;

import com.hizeric.logincore.events.RegisterEvent;
import com.hizeric.logincore.mojang.LookupResult;
import com.hizeric.logincore.mojang.RateBudget;
import com.hizeric.logincore.session.AccountCookie;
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
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;
import java.util.function.Consumer;

public final class RegisterCommand implements CommandExecutor, TabCompleter {

    private final JavaPlugin plugin;
    private final Executor workers;
    private final Storage storage;
    private final AuthState authState;
    private final AccountCookie accountCookie;
    private final String mode;
    private final BiFunction<String, String, LookupResult> nameLookup;
    private final RateBudget rateBudget;
    private final Consumer<Runnable> onMain;
    /** Snapshot at construction (main thread): FileConfiguration is not safe to read from workers. */
    private final boolean cookieEnabled;
    private final MiniMessage miniMessage = MiniMessage.miniMessage();

    /** Test seam: runs main-thread callbacks inline; production wiring passes a scheduling seam. */
    public RegisterCommand(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                           String mode, BiFunction<String, String, LookupResult> nameLookup,
                           RateBudget rateBudget) {
        this(plugin, workers, storage, authState, mode, nameLookup, rateBudget, Runnable::run);
    }

    public RegisterCommand(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                           String mode, BiFunction<String, String, LookupResult> nameLookup,
                           RateBudget rateBudget, Consumer<Runnable> onMain) {
        this.plugin = plugin;
        this.workers = workers;
        this.storage = storage;
        this.authState = authState;
        this.accountCookie = new AccountCookie(plugin);
        this.mode = mode;
        this.nameLookup = nameLookup;
        this.rateBudget = rateBudget;
        this.onMain = onMain;
        this.cookieEnabled = plugin.getConfig().getBoolean("cookie-enabled", true);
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
        if (args.length != 2) {
            message(sender, "<yellow>Usage: /register <password> <password>");
            return true;
        }
        if (InputSanitizer.hasControlChars(args[0]) || InputSanitizer.hasControlChars(args[1])) {
            message(sender, "<red>Invalid password.");
            return true;
        }
        if (!args[0].equals(args[1])) {
            message(sender, "<red>Passwords do not match.");
            return true;
        }
        if (!PasswordPolicy.valid(args[0])) {
            message(sender, "<red>Password must be between 6 and 72 bytes.");
            return true;
        }
        // One token per attempt caps both registrations and name lookups from the same IP.
        if (!rateBudget.tryAcquireBoth(remoteIp(player))) {
            message(sender, LoginCommand.THROTTLED);
            return true;
        }
        try {
            workers.execute(() -> register(sender, player, args[0]));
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

    private void register(CommandSender sender, Player player, String password) {
        String name = player.getName();
        try {
            String classification = storage.classification(name).get(5, TimeUnit.SECONDS).orElse(null);
            if ("PREMIUM".equalsIgnoreCase(classification)) {
                onMain.accept(() -> message(sender, "<red>Premium accounts do not use passwords."));
                return;
            }
            boolean needsOfflineClassification = "ENFORCE".equalsIgnoreCase(mode)
                && !"OFFLINE".equalsIgnoreCase(classification);
            if (needsOfflineClassification) {
                LookupResult result = nameLookup.apply(name, remoteIp(player));
                if (result == null || !result.isNotPremium()) {
                    String denial = result != null && result.isPremium()
                        ? "<red>Premium accounts do not use passwords."
                        : "<red>Unable to verify your account name. Try again later.";
                    onMain.accept(() -> message(sender, denial));
                    return;
                }
            }
            boolean registered = needsOfflineClassification
                ? storage.registerOffline(name, password).get(5, TimeUnit.SECONDS)
                : storage.registerPlayer(name, password).get(5, TimeUnit.SECONDS);
            if (!registered) {
                onMain.accept(() -> message(sender, "<red>That account is already registered. Use /login."));
                return;
            }
            storage.setLoggedIn(name).get(5, TimeUnit.SECONDS);
            storeAccountCookie(player);
            onMain.accept(() -> {
                if (!player.isOnline()) {
                    return;
                }
                authState.authenticate(player.getUniqueId());
                plugin.getServer().getPluginManager().callEvent(new RegisterEvent(player));
                message(sender, "<green>Account registered. You are now logged in.");
            });
        } catch (TimeoutException ex) {
            plugin.getLogger().log(java.util.logging.Level.WARNING, "Registration timed out for " + name, ex);
            onMain.accept(() -> message(sender, LoginCommand.SERVER_BUSY));
        } catch (Exception ex) {
            plugin.getLogger().log(java.util.logging.Level.WARNING, "Registration failed for " + name, ex);
            onMain.accept(() -> message(sender, "<red>Registration failed. Please try again."));
        }
    }

    /** Best-effort: a missing token or cookie failure must never fail registration. */
    private void storeAccountCookie(Player player) {
        if (!cookieEnabled) {
            return;
        }
        try {
            storage.issueRestoreToken(player.getName(), player.getAddress()).whenComplete((found, error) -> {
                if (error != null) {
                    plugin.getLogger().warning("Could not look up account token: " + error.getMessage());
                    return;
                }
                if (found == null || found.isEmpty()) {
                    return;
                }
                String token = found.get();
                if (token == null || token.isBlank()) {
                    return;
                }
                onMain.accept(() -> {
                    try {
                        accountCookie.store(player, token);
                    } catch (RuntimeException ex) {
                        plugin.getLogger().warning("Could not store account cookie: " + ex.getMessage());
                    }
                });
            });
        } catch (RuntimeException ex) {
            plugin.getLogger().warning("Could not look up account token: " + ex.getMessage());
        }
    }

    private static String remoteIp(Player player) {
        InetSocketAddress address = player.getAddress();
        if (address == null) {
            return RateBudget.GLOBAL_IP_BUCKET;
        }
        InetAddress inet = address.getAddress();
        return RateBudget.normalizeIp(inet == null ? address.getHostString() : inet.getHostAddress());
    }

    private void message(CommandSender sender, String text) {
        sender.sendMessage(miniMessage.deserialize(text));
    }
}
