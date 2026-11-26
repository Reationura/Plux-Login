package com.plux.login.security;

import java.io.ByteArrayOutputStream;

/** RFC 4648 Base32 without padding. */
public final class Base32 {
    private static final char[] ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".toCharArray();

    private Base32() {
    }

    public static String encode(byte[] data) {
        if (data == null) {
            throw new IllegalArgumentException("data must not be null");
        }
        StringBuilder result = new StringBuilder((data.length * 8 + 4) / 5);
        int buffer = 0;
        int bitsLeft = 0;
        for (byte value : data) {
            buffer = (buffer << 8) | (value & 0xFF);
            bitsLeft += 8;
            while (bitsLeft >= 5) {
                bitsLeft -= 5;
                result.append(ALPHABET[(buffer >>> bitsLeft) & 0x1F]);
            }
            buffer &= (1 << bitsLeft) - 1;
        }
        if (bitsLeft > 0) {
            result.append(ALPHABET[(buffer << (5 - bitsLeft)) & 0x1F]);
        }
        return result.toString();
    }

    public static byte[] decode(String encoded) {
        if (encoded == null) {
            throw new IllegalArgumentException("encoded must not be null");
        }
        int remainder = encoded.length() & 7;
        if (remainder == 1 || remainder == 3 || remainder == 6) {
            throw new IllegalArgumentException("Invalid unpadded Base32 length");
        }

        ByteArrayOutputStream result = new ByteArrayOutputStream(encoded.length() * 5 / 8);
        int buffer = 0;
        int bitsLeft = 0;
        for (int i = 0; i < encoded.length(); i++) {
            char c = encoded.charAt(i);
            int value;
            if (c >= 'A' && c <= 'Z') {
                value = c - 'A';
            } else if (c >= 'a' && c <= 'z') {
                value = c - 'a';
            } else if (c >= '2' && c <= '7') {
                value = c - '2' + 26;
            } else {
                throw new IllegalArgumentException("Invalid Base32 character");
            }

            buffer = (buffer << 5) | value;
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                bitsLeft -= 8;
                result.write((buffer >>> bitsLeft) & 0xFF);
                buffer &= (1 << bitsLeft) - 1;
            }
        }
        if (bitsLeft > 0 && buffer != 0) {
            throw new IllegalArgumentException("Non-zero Base32 padding bits");
        }
        return result.toByteArray();
    }
}
