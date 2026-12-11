package com.hizeric.logincore.command;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FailureTrackerTest {

    @Test
    void locksAfterFiveFailuresWithinTheWindowAndResetClearsIt() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.now());
        FailureTracker tracker = new FailureTracker(now::get);

        for (int attempt = 1; attempt <= 4; attempt++) {
            assertEquals(attempt, tracker.recordFailure("guy"));
            assertFalse(tracker.isLocked("guy"));
        }
        assertEquals(5, tracker.recordFailure("guy"));
        assertTrue(tracker.isLocked("guy"));

        tracker.reset("guy");
        assertFalse(tracker.isLocked("guy"));
        assertEquals(1, tracker.recordFailure("guy"));
    }

    @Test
    void settingsThresholdsAreReadAtUseTime() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.now());
        FailureTracker tracker = new FailureTracker(now::get);
        var login = new com.hizeric.logincore.config.Settings.LoginSettings(
            Duration.ofSeconds(60), 2, Duration.ofSeconds(10),
            com.hizeric.logincore.config.Settings.OnMaxFailures.KICK, Duration.ofMinutes(10));
        tracker.setThresholdsSupplier(() -> login);

        assertEquals(1, tracker.recordFailure("guy"));
        assertFalse(tracker.isLocked("guy"));
        assertEquals(2, tracker.recordFailure("guy"));
        assertTrue(tracker.isLocked("guy"));

        now.set(now.get().plus(Duration.ofSeconds(11)));
        assertFalse(tracker.isLocked("guy"), "configured 10s window lapses");
        assertEquals(1, tracker.recordFailure("guy"));
    }

    @Test
    void expiredWindowNoLongerLocksOrCounts() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.now());
        FailureTracker tracker = new FailureTracker(now::get);

        for (int attempt = 0; attempt < 5; attempt++) {
            tracker.recordFailure("guy");
        }
        assertTrue(tracker.isLocked("guy"));

        now.set(now.get().plus(Duration.ofSeconds(61)));
        assertFalse(tracker.isLocked("guy"));
        assertEquals(1, tracker.recordFailure("guy"));
    }
}
