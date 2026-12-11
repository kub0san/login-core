package com.hizeric.logincore.command;

import com.hizeric.logincore.auth.AuthService;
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
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Thin adapter: all password-login rules live in {@link AuthService}. */
public final class LoginCommand implements CommandExecutor, TabCompleter {

    static final String THROTTLED = AuthService.THROTTLED;
    static final String SERVER_BUSY = AuthService.SERVER_BUSY;
    static final String LOGIN_FAILED = AuthService.LOGIN_FAILED;

    private final AuthState authState;
    private final AuthService authService;
    private final MiniMessage miniMessage = MiniMessage.miniMessage();

    /** Test seam: runs main-thread callbacks inline; production wiring passes a scheduling seam. */
    public LoginCommand(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                        Predicate<Player> onPasswordLogin, RateBudget rateBudget) {
        this(plugin, workers, storage, authState, onPasswordLogin, rateBudget, Runnable::run);
    }

    public LoginCommand(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                        Predicate<Player> onPasswordLogin, RateBudget rateBudget,
                        Consumer<Runnable> onMain) {
        this(plugin, workers, storage, authState, onPasswordLogin, rateBudget, onMain, new FailureTracker());
    }

    public LoginCommand(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                        Predicate<Player> onPasswordLogin, RateBudget rateBudget,
                        Consumer<Runnable> onMain, FailureTracker failures) {
        this(authState, new AuthService(plugin, workers, storage, authState, onPasswordLogin,
            rateBudget, onMain, failures));
    }

    /** Production wiring: the shared service instance also used by dialogs and Bedrock forms. */
    public LoginCommand(JavaPlugin plugin, AuthState authState, AuthService authService) {
        this(authState, authService);
    }

    private LoginCommand(AuthState authState, AuthService authService) {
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
        if (args.length != 1) {
            message(sender, "<yellow>Usage: /login <password>");
            return true;
        }
        authService.submitLogin(player, args[0]);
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
