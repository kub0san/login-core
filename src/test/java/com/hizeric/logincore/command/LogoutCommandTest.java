package com.hizeric.logincore.command;

import com.hizeric.logincore.TestUuids;
import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.session.SessionSettings;
import com.hizeric.logincore.session.SessionStore;
import com.hizeric.logincore.storage.Storage;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LogoutCommandTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void logoutRevokesSessionsAndDeauthenticates() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("logout.db"))) {
            assertTrue(storage.registerPlayer("Steve", "secret12").get());
            SessionStore sessions = new SessionStore(storage);
            long now = System.currentTimeMillis();
            String raw = sessions.create("steve", "1.2.3.4", SessionSettings.IpMatch.EXACT,
                now, now + 86_400_000L, 3).get();
            AuthState state = new AuthState();
            Player player = player("Steve", TestUuids.of("Steve"), new CopyOnWriteArrayList<>());
            state.authenticate(player.getUniqueId());
            Consumer<Player> deauthenticate = p -> state.logout(p.getUniqueId());
            LogoutCommand command = new LogoutCommand(state, storage, sessions, Runnable::run, deauthenticate);

            command.onCommand(player, null, "logout", new String[0]);

            for (int attempt = 0; attempt < 100 && state.isAuthenticated(player.getUniqueId()); attempt++) {
                Thread.sleep(20);
            }
            assertFalse(state.isAuthenticated(player.getUniqueId()), "player is de-authenticated after /logout");
            assertTrue(sessions.findByCookie(raw, "steve").get().orElseThrow().candidate().revoked(),
                "SELF_LOGOUT revokes the live session");
        }
    }

    @Test
    void logoutWhenUnauthenticatedDoesNothing() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("logout-anon.db"))) {
            AuthState state = new AuthState();
            List<String> messages = new CopyOnWriteArrayList<>();
            Player player = player("Steve", TestUuids.of("Steve"), messages);
            LogoutCommand command = new LogoutCommand(state, storage, new SessionStore(storage),
                Runnable::run, p -> { throw new AssertionError("must not de-authenticate"); });

            command.onCommand(player, null, "logout", new String[0]);

            assertFalse(state.isAuthenticated(player.getUniqueId()));
            assertEquals(1, messages.size());
            assertTrue(messages.get(0).contains("not logged in"), messages.toString());
        }
    }

    private static Player player(String name, UUID uuid, List<String> messages) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getUniqueId" -> uuid;
                case "getName" -> name;
                case "isOnline" -> true;
                case "sendMessage" -> {
                    if (args != null && args.length > 0 && args[0] instanceof Component component) {
                        messages.add(PlainTextComponentSerializer.plainText().serialize(component));
                    }
                    yield null;
                }
                default -> null;
            });
    }
}
