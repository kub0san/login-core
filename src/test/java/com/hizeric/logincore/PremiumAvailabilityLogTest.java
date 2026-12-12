package com.hizeric.logincore;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PremiumAvailabilityLogTest {

    private static List<LogRecord> capture(java.util.function.Consumer<Logger> action) {
        Logger logger = Logger.getLogger("login-core-premium-availability-test");
        List<LogRecord> records = new ArrayList<>();
        Handler handler = new Handler() {
            @Override public void publish(LogRecord record) { records.add(record); }
            @Override public void flush() { }
            @Override public void close() { }
        };
        logger.addHandler(handler);
        try {
            action.accept(logger);
        } finally {
            logger.removeHandler(handler);
        }
        return records;
    }

    @Test
    void levelForUnavailableIsSevereInEnforceAndWarningElsewhere() {
        assertEquals(Level.SEVERE, LoginCore.premiumAvailabilityLevel("ENFORCE", false));
        assertEquals(Level.SEVERE, LoginCore.premiumAvailabilityLevel("enforce", false));
        assertEquals(Level.WARNING, LoginCore.premiumAvailabilityLevel("SHADOW", false));
        assertEquals(Level.WARNING, LoginCore.premiumAvailabilityLevel(null, false));
        assertEquals(Level.WARNING, LoginCore.premiumAvailabilityLevel("OFF", false));
        assertEquals(Level.INFO, LoginCore.premiumAvailabilityLevel("ENFORCE", true));
        assertEquals(Level.INFO, LoginCore.premiumAvailabilityLevel("SHADOW", true));
    }

    @Test
    void unavailableEnforceLogsSevereNotActive() {
        List<LogRecord> records = capture(logger ->
            LoginCore.logPremiumAvailability(logger, "ENFORCE", false));
        assertEquals(1, records.size());
        assertEquals(Level.SEVERE, records.get(0).getLevel());
        assertTrue(records.get(0).getMessage().contains("NOT active"), records.get(0).getMessage());
        assertTrue(records.get(0).getMessage().contains("will not run"), records.get(0).getMessage());
    }

    @Test
    void unavailableShadowLogsWarningNotActive() {
        List<LogRecord> records = capture(logger ->
            LoginCore.logPremiumAvailability(logger, "SHADOW", false));
        assertEquals(1, records.size());
        assertEquals(Level.WARNING, records.get(0).getLevel());
        assertTrue(records.get(0).getMessage().contains("NOT active"), records.get(0).getMessage());
    }

    @Test
    void availableLogsActiveAtInfo() {
        List<LogRecord> records = capture(logger ->
            LoginCore.logPremiumAvailability(logger, "ENFORCE", true));
        assertEquals(1, records.size());
        assertEquals(Level.INFO, records.get(0).getLevel());
        assertTrue(records.get(0).getMessage().contains("is active in ENFORCE mode"),
            records.get(0).getMessage());
        assertFalse(records.get(0).getMessage().contains("NOT active"));
    }
}
