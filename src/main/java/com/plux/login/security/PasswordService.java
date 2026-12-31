package com.plux.login.security;

import org.mindrot.jbcrypt.BCrypt;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class PasswordService {
    private static final Pattern BCRYPT_PATTERN = Pattern.compile(
            "^\\$2([aby])\\$(\\d{2})\\$([./A-Za-z0-9]{53})$");
    private static final Pattern HEX_64_PATTERN = Pattern.compile("^[0-9a-fA-F]{64}$");
    private static final Pattern DECIMAL_PATTERN = Pattern.compile("^[0-9]+$");
    private static final int MAX_PBKDF2_ITERATIONS = 1_000_000;
    private static final int MAX_PBKDF2_OUTPUT_BYTES = 128;

    private volatile int bcryptCost;

    public PasswordService(int bcryptCost) {
        this.bcryptCost = Math.max(10, Math.min(14, bcryptCost));
    }

    /** 允许在配置热重载后更新 BCrypt cost；取值范围与构造器一致钳制到 10-14。 */
    public void setBcryptCost(int bcryptCost) {
        this.bcryptCost = Math.max(10, Math.min(14, bcryptCost));
    }

    public int getBcryptCost() {
        return bcryptCost;
    }

    public String hash(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("raw must not be null");
        }
        return BCrypt.hashpw(raw, BCrypt.gensalt(bcryptCost));
    }

    public Verification verify(String raw, String stored) {
        if (raw == null || stored == null || stored.isEmpty()) {
            return Verification.failure();
        }
        try {
            if (HEX_64_PATTERN.matcher(stored).matches()) {
                boolean matches = MessageDigest.isEqual(
                        sha256(raw.getBytes(StandardCharsets.UTF_8)), decodeHex(stored));
                return matches ? Verification.legacySuccess() : Verification.failure();
            }

            if (stored.startsWith("$SHA$")) {
                return verifyAuthMeSha(raw, stored);
            }

            Matcher bcrypt = BCRYPT_PATTERN.matcher(stored);
            if (bcrypt.matches()) {
                String normalized = stored.charAt(2) == 'a' ? stored
                        : stored.substring(0, 2) + "a" + stored.substring(3);
                boolean matches = BCrypt.checkpw(raw, normalized);
                return new Verification(matches, matches && needsRehash(stored));
            }

            if (stored.startsWith("pbkdf2_sha256$")) {
                return verifyPbkdf2(raw, stored);
            }
        } catch (GeneralSecurityException | RuntimeException e) {
            return Verification.failure();
        }
        return Verification.failure();
    }

    public boolean needsRehash(String stored) {
        if (stored == null || stored.isEmpty()) {
            return false;
        }
        try {
            Matcher bcrypt = BCRYPT_PATTERN.matcher(stored);
            if (bcrypt.matches()) {
                return Integer.parseInt(bcrypt.group(2)) != bcryptCost;
            }
            return HEX_64_PATTERN.matcher(stored).matches()
                    || validAuthMeSha(stored)
                    || validPbkdf2(stored);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private Verification verifyAuthMeSha(String raw, String stored) throws GeneralSecurityException {
        String[] parts = stored.split("\\$", -1);
        if (parts.length != 4 || !parts[0].isEmpty() || !"SHA".equals(parts[1])
                || parts[2].isEmpty() || !HEX_64_PATTERN.matcher(parts[3]).matches()) {
            return Verification.failure();
        }
        byte[] innerHex = toLowerHex(sha256(raw.getBytes(StandardCharsets.UTF_8)))
                .getBytes(StandardCharsets.US_ASCII);
        byte[] salted = new byte[innerHex.length + parts[2].getBytes(StandardCharsets.UTF_8).length];
        System.arraycopy(innerHex, 0, salted, 0, innerHex.length);
        byte[] salt = parts[2].getBytes(StandardCharsets.UTF_8);
        System.arraycopy(salt, 0, salted, innerHex.length, salt.length);
        boolean matches = MessageDigest.isEqual(sha256(salted), decodeHex(parts[3]));
        Arrays.fill(salted, (byte) 0);
        return matches ? Verification.legacySuccess() : Verification.failure();
    }

    private Verification verifyPbkdf2(String raw, String stored) throws GeneralSecurityException {
        String[] parts = stored.split("\\$", -1);
        if (!validPbkdf2Parts(parts)) {
            return Verification.failure();
        }
        int iterations = Integer.parseInt(parts[1]);
        int outputBytes = parts[3].length() / 2;
        PBEKeySpec spec = new PBEKeySpec(raw.toCharArray(),
                parts[2].getBytes(StandardCharsets.UTF_8), iterations, outputBytes * 8);
        byte[] derived = null;
        try {
            derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec).getEncoded();
            boolean matches = MessageDigest.isEqual(derived, decodeHex(parts[3]));
            return matches ? Verification.legacySuccess() : Verification.failure();
        } finally {
            spec.clearPassword();
            if (derived != null) {
                Arrays.fill(derived, (byte) 0);
            }
        }
    }

    private boolean validAuthMeSha(String stored) {
        String[] parts = stored.split("\\$", -1);
        return parts.length == 4 && parts[0].isEmpty() && "SHA".equals(parts[1])
                && !parts[2].isEmpty() && HEX_64_PATTERN.matcher(parts[3]).matches();
    }

    private boolean validPbkdf2(String stored) {
        return stored.startsWith("pbkdf2_sha256$") && validPbkdf2Parts(stored.split("\\$", -1));
    }

    private static boolean validPbkdf2Parts(String[] parts) {
        if (parts.length != 4 || !"pbkdf2_sha256".equals(parts[0])
                || !DECIMAL_PATTERN.matcher(parts[1]).matches() || parts[2].isEmpty()
                || parts[3].isEmpty() || (parts[3].length() & 1) != 0
                || !parts[3].matches("[0-9a-fA-F]+")) {
            return false;
        }
        try {
            int iterations = Integer.parseInt(parts[1]);
            int outputBytes = parts[3].length() / 2;
            return iterations > 0 && iterations <= MAX_PBKDF2_ITERATIONS
                    && outputBytes > 0 && outputBytes <= MAX_PBKDF2_OUTPUT_BYTES;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static byte[] sha256(byte[] value) throws GeneralSecurityException {
        return MessageDigest.getInstance("SHA-256").digest(value);
    }

    private static byte[] decodeHex(String value) {
        byte[] result = new byte[value.length() / 2];
        for (int i = 0; i < result.length; i++) {
            int high = Character.digit(value.charAt(i * 2), 16);
            int low = Character.digit(value.charAt(i * 2 + 1), 16);
            if (high < 0 || low < 0) {
                throw new IllegalArgumentException("Invalid hexadecimal value");
            }
            result[i] = (byte) ((high << 4) | low);
        }
        return result;
    }

    private static String toLowerHex(byte[] value) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] result = new char[value.length * 2];
        for (int i = 0; i < value.length; i++) {
            int unsigned = value[i] & 0xFF;
            result[i * 2] = digits[unsigned >>> 4];
            result[i * 2 + 1] = digits[unsigned & 0x0F];
        }
        return new String(result);
    }

    public static final class Verification {
        private static final Verification FAILURE = new Verification(false, false);

        private final boolean success;
        private final boolean needsRehash;

        private Verification(boolean success, boolean needsRehash) {
            this.success = success;
            this.needsRehash = needsRehash;
        }

        private static Verification failure() {
            return FAILURE;
        }

        private static Verification legacySuccess() {
            return new Verification(true, true);
        }

        public boolean isSuccess() {
            return success;
        }

        public boolean needsRehash() {
            return needsRehash;
        }
    }
}
