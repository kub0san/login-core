package com.hizeric.logincore.mojang;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/** Single source of truth for escaping Mojang URL segments. Null encodes to the empty string. */
public final class MojangEncoder {

    private MojangEncoder() {
    }

    /** Path-segment encoding: form encoding with {@code +} rewritten to {@code %20}. */
    public static String encodePath(String value) {
        return encodeQuery(value).replace("+", "%20");
    }

    /** Query-parameter encoding (form semantics; a space stays {@code +}). */
    public static String encodeQuery(String value) {
        return value == null ? "" : URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
