package com.hizeric.logincore.command;

import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.session.SessionStore;
import com.hizeric.logincore.storage.Storage;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** {@code /logout}: revokes the caller's persistent sessions and de-authenticates this connection. */
public final class LogoutCommand implements CommandExecutor, TabCompleter {

    private final AuthState authState;
    private final Storage storage;
    private final SessionStore sessions;
    private final Consumer<Runnable> onMain;
    private final Consumer<Player> deauthenticate;
    private final MiniMessage miniMessage = MiniMessage.miniMessage();

    public LogoutCommand(AuthState authState, Storage storage, SessionStore sessions,
                         Consumer<Runnable> onMain, Consumer<Player> deauthenticate) {
        this.authState = authState;
        this.storage = storage;
        this.sessions = sessions;
        this.onMain = onMain;
        this.deauthenticate = deauthenticate;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            message(sender, "<red>Players only.");
            return true;
        }
        if (!authState.isAuthenticated(player.getUniqueId())) {
            message(sender, "<yellow>You are not logged in.");
            return true;
        }
        String nameLower = player.getName().toLowerCase(Locale.ROOT);
        CompletableFuture<?> revoke = sessions == null
            ? CompletableFuture.completedFuture(null)
            : sessions.revokeAll(nameLower, "SELF_LOGOUT", System.currentTimeMillis());
        revoke.thenCompose(ignored -> storage == null
                ? CompletableFuture.completedFuture(null)
                : storage.setLoggedOut(player.getName()))
            .whenComplete((ignored, error) -> onMain.accept(() -> {
                if (error != null) {
                    message(player, "<red>Logout failed. Please try again.");
                    return;
                }
                deauthenticate.accept(player);
                message(player, "<green>You have been logged out.");
            }));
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
