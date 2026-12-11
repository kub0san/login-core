package com.hizeric.logincore.bedrock;

import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.UUID;
import java.util.function.Consumer;

/**
 * Floodgate-backed Bedrock seam. The Floodgate implementation is loaded reflectively so that
 * servers without Floodgate never load Floodgate or Cumulus classes.
 *
 * <p>Trust rule: Bedrock status is whatever Floodgate's API says for a UUID. Never infer it from a
 * UUID prefix or a name prefix, because both are client-controlled in LOGIN_START.
 */
public interface BedrockSupport {

    /** Form submission. {@code confirm} is null for login forms. Values are raw; the caller validates. */
    record Submission(String password, String confirm) {
    }

    /** Floodgate-verified only. Any API failure returns false (fail closed). */
    boolean isBedrock(UUID uuid);

    /** True only when Floodgate reports this Bedrock player as linked to a Java account. Fail closed. */
    default boolean isLinked(UUID uuid) {
        return false;
    }

    /**
     * True only when Floodgate knows this UUID AND its corrected username equals {@code loginName}.
     * Use this, not {@link #isBedrock}, to skip the Java name and premium checks at LOGIN_START.
     * The UUID hint is client-controlled: an attacker can send an online Bedrock player's UUID
     * together with a premium name such as "Notch". Matching the name closes that hole. Callers must
     * also require the connection to come from a trusted Geyser address (see the guide, B3).
     */
    boolean matchesLogin(UUID uuid, String loginName);

    /**
     * Sends a login (registered = true) or register (registered = false) form to a Bedrock player.
     * Returns false when no form could be sent; the caller must then fall back to the text commands.
     */
    boolean sendAuthForm(Player player, boolean registered, Consumer<Submission> onSubmit, Runnable onClosed);

    boolean available();

    BedrockSupport DISABLED = new BedrockSupport() {
        @Override
        public boolean isBedrock(UUID uuid) {
            return false;
        }

        @Override
        public boolean isLinked(UUID uuid) {
            return false;
        }

        @Override
        public boolean matchesLogin(UUID uuid, String loginName) {
            return false;
        }

        @Override
        public boolean sendAuthForm(Player player, boolean registered,
                                    Consumer<Submission> onSubmit, Runnable onClosed) {
            return false;
        }

        @Override
        public boolean available() {
            return false;
        }
    };

    /** Loads the Floodgate implementation only when the Floodgate plugin is present. */
    static BedrockSupport load(Plugin plugin) {
        // Plugin name verified against Floodgate's published plugin.yml (name: floodgate).
        if (plugin.getServer().getPluginManager().getPlugin("floodgate") == null) {
            return DISABLED;
        }
        try {
            Class<?> implementation = Class.forName("com.hizeric.logincore.bedrock.FloodgateBedrockSupport");
            return (BedrockSupport) implementation.getConstructor(Plugin.class).newInstance(plugin);
        } catch (ReflectiveOperationException | LinkageError ex) {
            plugin.getLogger().warning("Bedrock support disabled, Floodgate API could not be loaded: " + ex);
            return DISABLED;
        }
    }
}
