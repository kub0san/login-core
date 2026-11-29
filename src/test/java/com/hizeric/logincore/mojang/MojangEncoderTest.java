package com.hizeric.logincore.mojang;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MojangEncoderTest {

    @Test
    void pathEncodesEveryReservedCharacterAndUnicode() {
        assertEquals("%2F%25%20%3F%23%26%3D%2B", MojangEncoder.encodePath("/% ?#&=+"));
        assertEquals("Notch%C3%9C", MojangEncoder.encodePath("NotchÜ"));
        assertEquals("a%2Fb%3Fc%20d%25e", MojangEncoder.encodePath("a/b?c d%e"));
        assertEquals("", MojangEncoder.encodePath(""));
        assertEquals("", MojangEncoder.encodePath(null));
    }

    @Test
    void queryKeepsFormSemanticsAndNullSafety() {
        assertEquals("a%2Fb%3Fc+d%25e", MojangEncoder.encodeQuery("a/b?c d%e"));
        assertEquals("", MojangEncoder.encodeQuery(null));
    }
}
