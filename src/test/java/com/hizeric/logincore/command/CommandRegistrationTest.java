package com.hizeric.logincore.command;

import org.bukkit.command.CommandExecutor;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandRegistrationTest {

    /** Every command declared in plugin.yml; deleting one from the descriptor must fail here. */
    static final Set<String> DECLARED_COMMANDS = Set.of(
        "logincore", "login", "register", "changepassword", "claim", "logout");

    @Test
    void pluginYmlDeclaresAllCommands() throws Exception {
        YamlConfiguration yaml = new YamlConfiguration();
        try (InputStream resource = getClass().getClassLoader().getResourceAsStream("plugin.yml")) {
            assertNotNull(resource);
            yaml.load(new InputStreamReader(resource, StandardCharsets.UTF_8));
        }

        ConfigurationSection commands = yaml.getConfigurationSection("commands");
        assertNotNull(commands);
        assertEquals(DECLARED_COMMANDS,
            commands.getKeys(false).stream().collect(Collectors.toSet()));
        assertEquals("/logincore status [name]|reload", yaml.getString("commands.logincore.usage"));
        assertEquals("/login <password>", yaml.getString("commands.login.usage"));
        assertEquals("/register <password> <password>", yaml.getString("commands.register.usage"));
        assertEquals("/changepassword <old> <new>", yaml.getString("commands.changepassword.usage"));
        assertEquals("/claim <old-username> <password>", yaml.getString("commands.claim.usage"));
        assertEquals("/logout", yaml.getString("commands.logout.usage"));
    }

    @Test
    void everyDeclaredCommandIsAnExecutorAndTabCompleter() {
        for (Class<?> type : new Class<?>[]{
                AdminCommand.class, LoginCommand.class, RegisterCommand.class,
                ChangepasswordCommand.class, ClaimCommand.class, LogoutCommand.class}) {
            assertTrue(CommandExecutor.class.isAssignableFrom(type), type.getName());
            assertTrue(TabCompleter.class.isAssignableFrom(type), type.getName());
        }
    }
}
