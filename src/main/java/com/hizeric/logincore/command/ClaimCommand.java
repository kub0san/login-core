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
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.logging.Level;

/**
 * Authenticated offline rename: /claim <old-username> <password>. Verifies the old account
 * password, transfers the account and stable offline UUID to the current name, then kicks so
 * Paper reconstructs the player with the original UUID on reconnect. Never authenticates the
 * temporary (new-name) session in place.
 */
public final class ClaimCommand implements CommandExecutor, TabCompleter {

    private final RateBudget rateBudget;
    private final JavaPlugin plugin;
    private final Executor workers;
    private final Storage storage;
    private final AuthState authState;
    private final Consumer<Runnable> onMain;
    private final MiniMessage miniMessage = MiniMessage.miniMessage();
    private final Set<UUID> inFlight = ConcurrentHashMap.newKeySet();

    public ClaimCommand(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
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
        if (authState.isAuthenticated(player.getUniqueId())) {
            message(sender, "<red>You are already logged in. Run /claim before logging in under your new name.");
            return true;
        }
        UUID playerId = player.getUniqueId();
        if (playerId != null && !inFlight.add(playerId)) {
            message(sender, "<yellow>Claim already in progress.");
            return true;
        }
        if (args.length != 2) {
            if (playerId != null) inFlight.remove(playerId);
            message(sender, "<yellow>Usage: /claim <old-username> <password>");
            return true;
        }
        if (InputSanitizer.hasControlChars(args[0]) || InputSanitizer.hasControlChars(args[1])) {
            if (playerId != null) inFlight.remove(playerId);
            message(sender, "<red>Invalid input.");
            return true;
        }
        if (!rateBudget.tryAcquireBoth(remoteIp(player))) {
            if (playerId != null) inFlight.remove(playerId);
            message(sender, "<red>Too many attempts. Please wait a moment.");
            return true;
        }
        // Capture the name here (command thread); the worker must not read Bukkit player state.
        String currentName = player.getName();
        try {
            workers.execute(() -> claim(sender, player, playerId, currentName, args[0].trim(), args[1]));
        } catch (RejectedExecutionException ex) {
            if (playerId != null) inFlight.remove(playerId);
            message(sender, "<red>Server is busy. Please try again.");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        return List.of();
    }

    private void claim(CommandSender sender, Player player, UUID playerId, String currentName,
                       String oldName, String password) {
        try {
            if (oldName.toLowerCase(Locale.ROOT).equals(currentName.toLowerCase(Locale.ROOT))) {
                onMain.accept(() -> message(sender, "<red>Your current name is already that account's name."));
                return;
            }
            if ("PREMIUM".equalsIgnoreCase(storage.classification(oldName).get().orElse(null))) {
                onMain.accept(() -> message(sender, "<red>Premium accounts do not use /claim."));
                return;
            }
            if (!storage.verifyPassword(oldName, password).get()) {
                onMain.accept(() -> message(sender, "<red>Incorrect password for that account."));
                return;
            }
            Storage.OfflineTransferResult result =
                storage.transferOfflineIdentity(oldName, currentName).get();
            switch (result) {
                case COMMITTED -> onMain.accept(() -> {
                    if (!player.isOnline()) {
                        return;
                    }
                    message(sender, "<green>Account moved to " + currentName + ". Reconnect to load your data.");
                    player.kick(miniMessage.deserialize(
                        "<green>Identity claimed. Please reconnect under " + currentName + "."));
                });
                case NOT_FOUND -> onMain.accept(() -> message(sender,
                    "<red>No offline account or identity found for that name."));
                case CONFLICT -> onMain.accept(() -> message(sender,
                    "<red>That name or identity is already taken. Please contact an administrator."));
            }
        } catch (Exception ex) {
            plugin.getLogger().log(Level.WARNING, "Claim failed for " + currentName, ex);
            onMain.accept(() -> message(sender, "<red>Claim failed. Please try again."));
        } finally {
            if (playerId != null) {
                onMain.accept(() -> inFlight.remove(playerId));
            }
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
}
