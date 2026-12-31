package com.plux.login.security;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

public class Base32Test {
    @Test
    public void rfc4648Vectors() {
        assertVector("", "");
        assertVector("f", "MY");
        assertVector("fo", "MZXQ");
        assertVector("foo", "MZXW6");
        assertVector("foob", "MZXW6YQ");
        assertVector("fooba", "MZXW6YTB");
        assertVector("foobar", "MZXW6YTBOI");
    }

    @Test
    public void arbitraryLengthRoundTripAndLowerCaseInput() {
        for (int length = 0; length <= 64; length++) {
            byte[] value = new byte[length];
            for (int i = 0; i < length; i++) {
                value[i] = (byte) (i * 37 + length);
            }
            String encoded = Base32.encode(value);
            assertArrayEquals(value, Base32.decode(encoded));
            assertArrayEquals(value, Base32.decode(encoded.toLowerCase()));
        }
    }

    @Test
    public void rejectsPaddingInvalidLengthAndNonCanonicalTrailingBits() {
        assertInvalid("MY======");
        assertInvalid("A");
        assertInvalid("ABC");
        assertInvalid("ABCDEF");
        assertInvalid("MZ");
        assertInvalid("M0");
        try {
            Base32.decode(null);
            fail("null input must be rejected");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
    }

    private static void assertVector(String plain, String encoded) {
        byte[] bytes = plain.getBytes(StandardCharsets.UTF_8);
        assertEquals(encoded, Base32.encode(bytes));
        assertArrayEquals(bytes, Base32.decode(encoded));
    }

    private static void assertInvalid(String value) {
        try {
            Base32.decode(value);
            fail("Expected invalid Base32: " + value);
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
    }
}
