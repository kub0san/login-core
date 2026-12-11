package com.hizeric.logincore.bedrock;

import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Floodgate-backed implementation, reached only through {@link BedrockSupport#load} when the
 * Floodgate plugin is present.
 *
 * <p>All Floodgate/Cumulus calls are reflective: upstream publishes no release
 * {@code org.geysermc.floodgate:api} artifact (OpenCollab metadata lists only {@code -SNAPSHOT}
 * versions), so login-core cannot pin a compile-time release dependency without violating its
 * no-SNAPSHOT rule (see docs/SPIKE_RESULTS.md V1 and docs/DEVIATIONS.md). The reflective handles
 * below were verified with {@code javap} against the published Cumulus 1.1.2 release jar and the
 * Floodgate api 2.2.5-SNAPSHOT jar; runtime behaviour remains UNVERIFIED without a Geyser lane.
 * Every failure path fails closed.
 *
 * <p>Known limitation: Cumulus CustomForm inputs are plain text. The password is shown on screen and
 * is not masked. Disclose this in the docs and keep the Java dialog path as the default for Java players.
 */
public final class FloodgateBedrockSupport implements BedrockSupport {

    private final Plugin plugin;
    private final Object api;
    private final Method isFloodgatePlayer;
    private final Method getPlayer;
    private final Method getCorrectUsername;
    private final Method isLinked;
    private final Method sendForm;
    private final Method builderFactory;

    public FloodgateBedrockSupport(Plugin plugin) {
        this.plugin = plugin;
        Object resolvedApi = null;
        Method resolvedIsFloodgatePlayer = null;
        Method resolvedGetPlayer = null;
        Method resolvedGetCorrectUsername = null;
        Method resolvedIsLinked = null;
        Method resolvedSendForm = null;
        Method resolvedBuilderFactory = null;
        try {
            Class<?> apiClass = Class.forName("org.geysermc.floodgate.api.FloodgateApi");
            resolvedApi = apiClass.getMethod("getInstance").invoke(null);
            resolvedIsFloodgatePlayer = apiClass.getMethod("isFloodgatePlayer", UUID.class);
            resolvedGetPlayer = apiClass.getMethod("getPlayer", UUID.class);
            Class<?> floodgatePlayer = Class.forName("org.geysermc.floodgate.api.player.FloodgatePlayer");
            resolvedGetCorrectUsername = floodgatePlayer.getMethod("getCorrectUsername");
            resolvedIsLinked = floodgatePlayer.getMethod("isLinked");
            Class<?> formBuilder = Class.forName("org.geysermc.cumulus.form.util.FormBuilder");
            resolvedSendForm = apiClass.getMethod("sendForm", UUID.class, formBuilder);
            Class<?> customForm = Class.forName("org.geysermc.cumulus.form.CustomForm");
            resolvedBuilderFactory = customForm.getMethod("builder");
        } catch (ReflectiveOperationException | LinkageError ex) {
            if (plugin != null) {
                plugin.getLogger().warning("Bedrock support disabled, Floodgate API could not be loaded: " + ex);
            }
            resolvedApi = null;
        }
        this.api = resolvedApi;
        this.isFloodgatePlayer = resolvedIsFloodgatePlayer;
        this.getPlayer = resolvedGetPlayer;
        this.getCorrectUsername = resolvedGetCorrectUsername;
        this.isLinked = resolvedIsLinked;
        this.sendForm = resolvedSendForm;
        this.builderFactory = resolvedBuilderFactory;
    }

    @Override
    public boolean available() {
        return api != null;
    }

    @Override
    public boolean isBedrock(UUID uuid) {
        if (uuid == null || api == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(isFloodgatePlayer.invoke(api, uuid));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
            // Fail closed: an API failure must never make a player Bedrock or grant a bypass.
            return false;
        }
    }

    @Override
    public boolean isLinked(UUID uuid) {
        Object player = floodgatePlayer(uuid);
        if (player == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(isLinked.invoke(player));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
            return false;
        }
    }

    @Override
    public boolean matchesLogin(UUID uuid, String loginName) {
        Object player = floodgatePlayer(uuid);
        if (player == null || loginName == null) {
            return false;
        }
        try {
            Object correctUsername = getCorrectUsername.invoke(player);
            return loginName.equals(correctUsername);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private Object floodgatePlayer(UUID uuid) {
        if (uuid == null || api == null) {
            return null;
        }
        try {
            return getPlayer.invoke(api, uuid);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
            return null;
        }
    }

    @Override
    public boolean sendAuthForm(Player player, boolean registered,
                                Consumer<Submission> onSubmit, Runnable onClosed) {
        try {
            if (api == null || builderFactory == null) {
                return false;
            }
            Object builder = builderFactory.invoke(null);
            builder = callBuilder(builder, "title", registered ? "Login" : "Register");
            builder = callBuilder(builder, "label", registered
                ? "Enter your account password."
                : "Choose a password (6 to 72 bytes), then type it again.");
            builder = callBuilder(builder, "input", "Password", "password", "");
            if (!registered) {
                builder = callBuilder(builder, "input", "Confirm password", "password", "");
            }
            builder.getClass().getMethod("closedOrInvalidResultHandler", Runnable.class)
                .invoke(builder, onClosed);
            builder.getClass().getMethod("validResultHandler", Consumer.class)
                .invoke(builder, (Consumer<Object>) response -> {
                    try {
                        // Sequential read: labels are not visible entries, so the first call reads
                        // the first input and the second call reads the second input.
                        Method asInput = response.getClass().getMethod("asInput");
                        String password = (String) asInput.invoke(response);
                        String confirm = registered ? null : (String) asInput.invoke(response);
                        onSubmit.accept(new Submission(password == null ? "" : password, confirm));
                    } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
                        onClosed.run();
                    }
                });
            Object sent = sendForm.invoke(api, player.getUniqueId(), builder);
            return Boolean.TRUE.equals(sent);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("Could not send Bedrock auth form to " + player.getName() + ": " + ex);
            return false;
        }
    }

    private static Object callBuilder(Object builder, String method, String... args) throws ReflectiveOperationException {
        Class<?>[] types = new Class<?>[args.length];
        java.util.Arrays.fill(types, String.class);
        return builder.getClass().getMethod(method, types).invoke(builder, (Object[]) args);
    }
}
