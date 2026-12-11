package com.hizeric.logincore.command;

import com.hizeric.logincore.auth.AuthService;
import com.hizeric.logincore.mojang.LookupResult;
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
import java.util.concurrent.Executor;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/** Thin adapter: all registration rules live in {@link AuthService}. */
public final class RegisterCommand implements CommandExecutor, TabCompleter {

    private final AuthState authState;
    private final AuthService authService;
    private final MiniMessage miniMessage = MiniMessage.miniMessage();

    /** Test seam: runs main-thread callbacks inline; production wiring passes a scheduling seam. */
    public RegisterCommand(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                           String mode, BiFunction<String, String, LookupResult> nameLookup,
                           RateBudget rateBudget) {
        this(plugin, authState, new AuthService(plugin, workers, storage, authState, mode, nameLookup,
            rateBudget, Runnable::run, plugin.getConfig().getBoolean("cookie-enabled", true)));
    }

    public RegisterCommand(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                           String mode, BiFunction<String, String, LookupResult> nameLookup,
                           RateBudget rateBudget, Consumer<Runnable> onMain) {
        this(plugin, authState, new AuthService(plugin, workers, storage, authState, mode, nameLookup,
            rateBudget, onMain, plugin.getConfig().getBoolean("cookie-enabled", true)));
    }

    /** Production wiring: the shared service instance also used by dialogs and Bedrock forms. */
    public RegisterCommand(JavaPlugin plugin, AuthState authState, AuthService authService) {
        this.authState = authState;
        this.authService = authService;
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
        authService.submitRegister(player, args[0], args[1]);
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return List.of();
    }

    private void message(CommandSender sender, String text) {
        sender.sendMessage(miniMessage.deserialize(text));
    }
}
