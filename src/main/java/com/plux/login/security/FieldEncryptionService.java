package com.plux.login.security;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;

public final class FieldEncryptionService {
    private static final String PREFIX = "PLX1:";
    private static final String BLIND_INDEX_PURPOSE = "PluxLogin:blind-index:v1:";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final KeyManager keyManager;

    public FieldEncryptionService(KeyManager keyManager) {
        if (keyManager == null) {
            throw new IllegalArgumentException("keyManager must not be null");
        }
        this.keyManager = keyManager;
    }

    public String encrypt(UUID owner, String field, String plain) {
        if (plain == null || plain.isEmpty()) {
            return null;
        }
        if (isEncrypted(plain)) {
            return plain;
        }
        validateContext(owner, field);
        byte[] iv = new byte[IV_BYTES];
        RANDOM.nextBytes(iv);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, keyManager.dataKey(), new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad(owner, field));
            byte[] encrypted = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            return PREFIX + keyManager.getKeyId() + ":"
                    + Base64.getEncoder().encodeToString(iv) + ":"
                    + Base64.getEncoder().encodeToString(encrypted);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to encrypt field", e);
        }
    }

    public String decrypt(UUID owner, String field, String stored) {
        if (stored == null || stored.isEmpty()) {
            return null;
        }
        if (!isEncrypted(stored)) {
            return stored;
        }
        validateContext(owner, field);
        try {
            String[] parts = stored.split(":", -1);
            if (parts.length != 4 || !"PLX1".equals(parts[0])) {
                throw new IllegalStateException("Invalid encrypted field envelope");
            }
            if (!keyManager.getKeyId().equals(parts[1])) {
                throw new IllegalStateException("Unknown encryption key ID");
            }
            byte[] iv = Base64.getDecoder().decode(parts[2]);
            byte[] encrypted = Base64.getDecoder().decode(parts[3]);
            if (iv.length != IV_BYTES || encrypted.length < TAG_BITS / 8) {
                throw new IllegalStateException("Invalid encrypted field lengths");
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, keyManager.dataKey(), new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad(owner, field));
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("Encrypted field authentication failed", e);
        }
    }

    public String blindIndex(String field, String normalizedValue) {
        if (field == null || field.isEmpty() || normalizedValue == null || normalizedValue.isEmpty()) {
            return null;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(keyManager.hmacKey());
            byte[] result = mac.doFinal((BLIND_INDEX_PURPOSE + field + ":" + normalizedValue)
                    .getBytes(StandardCharsets.UTF_8));
            char[] digits = "0123456789abcdef".toCharArray();
            char[] hex = new char[result.length * 2];
            for (int i = 0; i < result.length; i++) {
                int value = result[i] & 0xFF;
                hex[i * 2] = digits[value >>> 4];
                hex[i * 2 + 1] = digits[value & 0x0F];
            }
            return new String(hex);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to calculate blind index", e);
        }
    }

    public boolean isEncrypted(String value) {
        return value != null && value.startsWith(PREFIX);
    }

    public String getKeyId() {
        return keyManager.getKeyId();
    }

    public static String normalizeEmail(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        return normalized.isEmpty() ? null : normalized;
    }

    public static String normalizeQQ(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.trim();
        return normalized.isEmpty() ? null : normalized;
    }

    private static byte[] aad(UUID owner, String field) {
        return (owner.toString() + ":" + field).getBytes(StandardCharsets.UTF_8);
    }

    private static void validateContext(UUID owner, String field) {
        if (owner == null) {
            throw new IllegalArgumentException("owner must not be null");
        }
        if (field == null || field.isEmpty()) {
            throw new IllegalArgumentException("field must not be empty");
        }
    }
}
