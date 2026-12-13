package com.hizeric.logincore;

import io.papermc.paper.event.connection.PlayerConnectionValidateLoginEvent;
import org.bukkit.command.PluginCommand;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.PluginDescriptionFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Boot smoke: enables the real plugin class with the real {@code plugin.yml} descriptor
 * (classpath resource) and runs the actual {@code onEnable}/{@code onDisable} via
 * MockBukkit's plugin manager ({@code setEnabled} dispatches the lifecycle on Paper 26.3).
 *
 * <p>Why not {@code MockBukkit.load(Class)}: it ByteBuddy-subclasses the plugin class to
 * satisfy Paper's constructor classloader check, and {@code LoginCore} is {@code final}.
 * The faithful alternative exists — drop {@code final} from {@code LoginCore} and call
 * {@code MockBukkit.loadWith(LoginCore.class, pluginYmlStream)} (plain {@code load()} only
 * looks for {@code paper-plugin.yml}, yielding a command-less descriptor) — but this cluster
 * is test-only with no production changes, so that path was not taken. Instead the instance
 * is allocation-only (the suite's {@code TestPlugin} pattern) and wired through Paper's own
 * {@code JavaPlugin.init(...)} — the same field initialization a real server performs — with
 * a temp data folder. Everything after that (config preparation, storage open,
 * command/listener registration, shutdown drain) is production code.
 *
 * <p>Hermetic by the plugin's own optionality: PacketEvents and Floodgate are absent as
 * plugins, so premium/bedrock support degrade to no-ops, and {@code MojangClient}
 * construction performs no network I/O (lookups are on-demand only). The server is forced
 * offline because {@code onEnable} rightly refuses an online-mode server.
 */
class LoginCoreBootTest {

    @TempDir
    Path tempDir;

    @Test
    void pluginEnablesRegistersAllCommandsAndDisablesCleanly() throws Exception {
        ServerMock server = MockBukkit.mock();
        server.setOnlineMode(false);
        LoginCore plugin = null;
        try {
            plugin = enabledPlugin(server);

            assertTrue(plugin.isEnabled(), "plugin must be enabled after enablePlugin");

            for (String name : new String[]{"logincore", "login", "register", "changepassword", "claim", "logout"}) {
                PluginCommand command = plugin.getCommand(name);
                assertNotNull(command, "command /" + name);
                assertNotNull(command.getExecutor(), "executor for /" + name);
                assertNotNull(command.getTabCompleter(), "tab completer for /" + name);
            }

            LoginCore enabled = plugin;
            assertTrue(Arrays.stream(PlayerJoinEvent.getHandlerList().getRegisteredListeners()).anyMatch(h -> h.getPlugin() == enabled), "PlayerJoinEvent handler from LoginCore");
            assertTrue(Arrays.stream(PlayerConnectionValidateLoginEvent.getHandlerList().getRegisteredListeners()).anyMatch(h -> h.getPlugin() == enabled), "PlayerConnectionValidateLoginEvent handler from LoginCore");

            assertTrue(Files.isRegularFile(
                    plugin.getDataFolder().toPath().resolve("logincore.db")),
                "storage database must be initialized in the data folder");
            assertTrue(Files.isRegularFile(
                    plugin.getDataFolder().toPath().resolve("config.yml")),
                "config.yml must be materialized in the data folder");
        } finally {
            if (plugin != null && plugin.isEnabled()) {
                // Runs the real onDisable drain (pools, pearl persistence, storage close).
                server.getPluginManager().disablePlugin(plugin);
                // The drain is observable, not just exercised: listeners are unregistered
                // and both worker pools have terminated (onDisable awaits them) by return.
                LoginCore disabled = plugin;
                assertTrue(Arrays.stream(PlayerJoinEvent.getHandlerList().getRegisteredListeners())
                        .noneMatch(h -> h.getPlugin() == disabled),
                    "disablePlugin must unregister the plugin's listeners");
                assertTrue(poolTerminated(disabled, "workers"), "onDisable must drain the workers pool");
                assertTrue(poolTerminated(disabled, "bcryptWorkers"), "onDisable must drain the bcrypt pool");
            }
            MockBukkit.unmock();
        }
        assertTrue(plugin == null || !plugin.isEnabled(), "plugin must be disabled after disablePlugin");
    }

    private LoginCore enabledPlugin(ServerMock server) throws Exception {
        LoginCore plugin = allocate();
        PluginDescriptionFile description;
        try (InputStream resource = getClass().getClassLoader().getResourceAsStream("plugin.yml")) {
            assertNotNull(resource, "plugin.yml must be on the test classpath");
            description = new PluginDescriptionFile(resource);
        }
        Path dataFolder = tempDir.resolve("LoginCore");
        Files.createDirectories(dataFolder);
        // init(loader, server, desc, dataFolder, file, classLoader): dataFolder before file,
        // matching MockBukkit's own MockBukkitConfiguredPluginClassLoader.init call order.
        plugin.init(null, server, description, dataFolder.toFile(),
            tempDir.resolve("LoginCore.jar").toFile(), LoginCore.class.getClassLoader());
        server.getPluginManager().registerLoadedPlugin(plugin);
        server.getPluginManager().enablePlugin(plugin);
        return plugin;
    }

    private static boolean poolTerminated(LoginCore plugin, String fieldName) throws Exception {
        Field field = LoginCore.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        Object pool = field.get(plugin);
        return pool instanceof java.util.concurrent.ExecutorService executor && executor.isTerminated();
    }

    /** Allocates without the constructor (Paper requires a plugin classloader there); see class javadoc. */
    private static LoginCore allocate() throws Exception {
        Field field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        field.setAccessible(true);
        Object unsafe = field.get(null);
        Method allocate = unsafe.getClass().getMethod("allocateInstance", Class.class);
        return (LoginCore) allocate.invoke(unsafe, LoginCore.class);
    }
}
