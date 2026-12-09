package com.hizeric.logincore;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;

/** Stable per-name UUID for proxy players, so a "reconnect" in a test keeps the same identity. */
public final class TestUuids {

    private TestUuids() {
    }

    public static UUID of(String name) {
        return UUID.nameUUIDFromBytes(name.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
    }
}
