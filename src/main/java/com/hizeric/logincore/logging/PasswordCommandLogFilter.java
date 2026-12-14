package com.hizeric.logincore.logging;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.filter.AbstractFilter;

import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Masks password arguments of /login, /register, /changepassword and /claim in the
 * server log. Paper logs every executed command ("issued server command: /login ..."),
 * which would otherwise write typed (and dialog-submitted) passwords to latest.log.
 *
 * <p>Attached to the root {@link LoggerConfig} by message match, so it covers whichever
 * logger writes the command line (V7 in docs/SPIKE_RESULTS.md stays PARTIAL for 1.21.11).
 * A matching event is denied and re-logged once, masked, under the same logger name;
 * non-matching events pass through untouched (NEUTRAL) and are never dropped here.
 */
public final class PasswordCommandLogFilter extends AbstractFilter {

    private static final String MASK = "***";
    private static final Pattern COMMAND = Pattern.compile(
        "(?i)(/(?:[A-Za-z0-9_.-]+:)?(?:login|register|changepassword|claim))((?:\\s+\\S+)*)");

    private final ThreadLocal<Boolean> relogging = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /** Replaces every argument after a password command with {@code ***}; unchanged when absent. */
    static String mask(String message) {
        if (message == null || message.isEmpty()) {
            return message;
        }
        Matcher matcher = COMMAND.matcher(message);
        StringBuffer result = null;
        while (matcher.find()) {
            String args = matcher.group(2);
            if (args == null || args.isBlank()) {
                continue;
            }
            if (result == null) {
                result = new StringBuffer();
            }
            int argCount = args.trim().split("\\s+").length;
            matcher.appendReplacement(result,
                Matcher.quoteReplacement(matcher.group(1) + (" " + MASK).repeat(argCount)));
        }
        if (result == null) {
            return message;
        }
        matcher.appendTail(result);
        return result.toString();
    }

    @Override
    public Result filter(LogEvent event) {
        if (event == null || Boolean.TRUE.equals(relogging.get())) {
            return Result.NEUTRAL;
        }
        String formatted;
        try {
            formatted = event.getMessage() == null ? null : event.getMessage().getFormattedMessage();
        } catch (RuntimeException ex) {
            return Result.NEUTRAL;
        }
        if (formatted == null) {
            return Result.NEUTRAL;
        }
        String masked = mask(formatted);
        if (masked.equals(formatted)) {
            return Result.NEUTRAL;
        }
        relogging.set(Boolean.TRUE);
        try {
            String loggerName = event.getLoggerName() == null ? "" : event.getLoggerName();
            LogManager.getLogger(loggerName).log(event.getLevel(), masked);
        } catch (RuntimeException ignored) {
            // Masking must never break logging; the event is still denied below.
        } finally {
            relogging.remove();
        }
        return Result.DENY;
    }

    /** Attaches the filter to the root logger config; returns it for later removal (or null). */
    public static PasswordCommandLogFilter install(Logger pluginLogger) {
        try {
            if (!(LogManager.getContext(false) instanceof LoggerContext context)
                    || !(context.getConfiguration() instanceof Configuration configuration)) {
                pluginLogger.warning("Password log filter unavailable: no Log4j2 context.");
                return null;
            }
            LoggerConfig root = configuration.getRootLogger();
            PasswordCommandLogFilter filter = new PasswordCommandLogFilter();
            filter.start();
            root.addFilter(filter);
            context.updateLoggers();
            pluginLogger.info("Password log filter installed: password command arguments are masked in the server log.");
            return filter;
        } catch (RuntimeException | LinkageError ex) {
            pluginLogger.warning("Could not install the password log filter: " + ex.getMessage());
            return null;
        }
    }

    public static void uninstall(Object filterObject) {
        if (!(filterObject instanceof PasswordCommandLogFilter filter)) {
            return;
        }
        try {
            if (LogManager.getContext(false) instanceof LoggerContext context
                    && context.getConfiguration() instanceof Configuration configuration) {
                configuration.getRootLogger().removeFilter(filter);
                filter.stop();
                context.updateLoggers();
            }
        } catch (RuntimeException | LinkageError ignored) {
            // Best-effort: a stale filter after disable only keeps masking, which is safe.
        }
    }
}
