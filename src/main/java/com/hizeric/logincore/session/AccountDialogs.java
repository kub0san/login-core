package com.hizeric.logincore.session;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.List;

/** In-memory vanilla dialogs for the post-join register/login prompts. */
public final class AccountDialogs {

    // shortcut: Paper substitutes $(password) verbatim; an input containing spaces splits into
    // extra args and the /register (2) and /login (1) handlers reject the count, so injection fails
    // closed. Command handlers additionally reject control characters in every argument.
    static final String REGISTER_TEMPLATE = "register $(password) $(confirm)";
    static final String LOGIN_TEMPLATE = "login $(password)";

    // Loaded reflectively: a direct DialogLike.class reference fails class init with
    // NoClassDefFoundError on runtimes whose Adventure build predates the dialog API.
    private static final Class<?> DIALOG_LIKE = loadDialogLike();

    private static final boolean SUPPORTED = detectDialogApi();
    // Paper exposes Player#showDialog(DialogLike) only on newer Adventure builds; our 1.21.11
    // API jar predates it, so the call is bridged reflectively and falls back to plain commands.
    private static final Method SHOW_DIALOG = findShowDialog();

    private AccountDialogs() {
    }

    public static boolean isSupported() {
        return SUPPORTED;
    }

    /** True only when the runtime Player class exposes a showDialog method. */
    public static boolean canShow() {
        return SUPPORTED && SHOW_DIALOG != null;
    }

    /** True when Paper's dialog provider is installed (only on a running server). */
    public static boolean canBuild() {
        if (!SUPPORTED) {
            return false;
        }
        try {
            io.papermc.paper.registry.data.dialog.DialogInstancesProvider.instance();
            return true;
        } catch (LinkageError | RuntimeException ex) {
            return false;
        }
    }

    public static Dialog buildRegisterDialog() {
        DialogBase base = DialogBase.builder(Component.text("Register"))
            .inputs(List.of(
                DialogInput.text("password", Component.text("Password")).maxLength(100).build(),
                DialogInput.text("confirm", Component.text("Confirm password")).maxLength(100).build()))
            .body(List.of(DialogBody.plainMessage(
                Component.text("Enter a new password twice to secure your account."))))
            .canCloseWithEscape(false)
            .afterAction(DialogBase.DialogAfterAction.CLOSE)
            .build();
        return create(base, "Register", REGISTER_TEMPLATE);
    }

    public static Dialog buildLoginDialog() {
        DialogBase base = DialogBase.builder(Component.text("Login"))
            .inputs(List.of(DialogInput.text("password", Component.text("Password")).maxLength(100).build()))
            .body(List.of(DialogBody.plainMessage(
                Component.text("Enter your account password to log in."))))
            .canCloseWithEscape(false)
            .afterAction(DialogBase.DialogAfterAction.CLOSE)
            .build();
        return create(base, "Login", LOGIN_TEMPLATE);
    }

    /**
     * Login dialog whose button invokes {@code callback} directly with the dialog inputs instead
     * of dispatching a {@code /login} command, so the password never appears in the
     * "issued server command" log line. Signatures verified against the pinned 1.21.11 paper-api
     * jar with javap (DialogAction.customClick, DialogActionCallback, DialogResponseView.getText).
     */
    public static Dialog buildLoginDialog(io.papermc.paper.registry.data.dialog.action.DialogActionCallback callback) {
        DialogBase base = DialogBase.builder(Component.text("Login"))
            .inputs(List.of(DialogInput.text("password", Component.text("Password")).maxLength(100).build()))
            .body(List.of(DialogBody.plainMessage(
                Component.text("Enter your account password to log in."))))
            .canCloseWithEscape(false)
            .afterAction(DialogBase.DialogAfterAction.CLOSE)
            .build();
        return create(base, "Login", DialogAction.customClick(callback,
            ClickCallback.Options.builder().uses(1).build()));
    }

    /** Register variant of {@link #buildLoginDialog(io.papermc.paper.registry.data.dialog.action.DialogActionCallback)}. */
    public static Dialog buildRegisterDialog(io.papermc.paper.registry.data.dialog.action.DialogActionCallback callback) {
        DialogBase base = DialogBase.builder(Component.text("Register"))
            .inputs(List.of(
                DialogInput.text("password", Component.text("Password")).maxLength(100).build(),
                DialogInput.text("confirm", Component.text("Confirm password")).maxLength(100).build()))
            .body(List.of(DialogBody.plainMessage(
                Component.text("Enter a new password twice to secure your account."))))
            .canCloseWithEscape(false)
            .afterAction(DialogBase.DialogAfterAction.CLOSE)
            .build();
        return create(base, "Register", DialogAction.customClick(callback,
            ClickCallback.Options.builder().uses(1).build()));
    }

    /** Best-effort show on the main thread; returns false when the runtime has no dialog API. */
    public static boolean show(Player player, Dialog dialog) {
        if (!canShow() || player == null || dialog == null) {
            return false;
        }
        try {
            SHOW_DIALOG.invoke(player, dialog);
            return true;
        } catch (ReflectiveOperationException | RuntimeException ex) {
            return false;
        }
    }

    private static Dialog create(DialogBase base, String label, String commandTemplate) {
        return create(base, label, DialogAction.commandTemplate(commandTemplate));
    }

    private static Dialog create(DialogBase base, String label, DialogAction action) {
        ActionButton button = ActionButton.builder(Component.text(label))
            .action(action)
            .build();
        return Dialog.create(factory -> factory.empty()
            .base(base)
            .type(DialogType.multiAction(List.of(button)).columns(1).build()));
    }

    private static Class<?> loadDialogLike() {
        try {
            return Class.forName("net.kyori.adventure.dialog.DialogLike");
        } catch (ClassNotFoundException | LinkageError ex) {
            return null;
        }
    }

    private static boolean detectDialogApi() {
        try {
            Class.forName("io.papermc.paper.dialog.Dialog");
            return true;
        } catch (ClassNotFoundException | LinkageError ex) {
            return false;
        }
    }

    private static Method findShowDialog() {
        if (DIALOG_LIKE == null) {
            return null;
        }
        try {
            return Player.class.getMethod("showDialog", DIALOG_LIKE);
        } catch (NoSuchMethodException | LinkageError ignored) {
            // Fall through to a name/arity scan for runtimes with a differently typed parameter.
        }
        for (Method method : Player.class.getMethods()) {
            if (method.getName().equals("showDialog") && method.getParameterCount() == 1) {
                Class<?> parameter = method.getParameterTypes()[0];
                if (parameter.isAssignableFrom(DIALOG_LIKE)
                    || DIALOG_LIKE.isAssignableFrom(parameter)) {
                    return method;
                }
            }
        }
        return null;
    }
}
