package com.hizeric.logincore;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OnMainDisabledTest {

    @Test
    void disabledPluginDropsMainThreadAction() {
        AtomicBoolean ran = new AtomicBoolean();

        LoginCore.mainThread(TestPlugin.create()).accept(() -> ran.set(true));

        assertFalse(ran.get(), "a disabled plugin must not run Bukkit work inline on a worker thread");
    }

    @Test
    void disabledPluginLogsFineWhenDropping() {
        TestPlugin plugin = TestPlugin.create();
        Logger logger = plugin.getLogger();
        Level previousLevel = logger.getLevel();
        logger.setLevel(Level.FINE);
        List<LogRecord> records = new ArrayList<>();
        Handler recorder = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        recorder.setLevel(Level.FINE);
        logger.addHandler(recorder);
        try {
            LoginCore.mainThread(plugin).accept(() -> { });
            assertTrue(records.stream().anyMatch(record -> record.getLevel().intValue() <= Level.FINE.intValue()
                && record.getMessage().contains("Dropping")), "the drop must be visible at FINE level");
        } finally {
            logger.removeHandler(recorder);
            logger.setLevel(previousLevel);
        }
    }
}
