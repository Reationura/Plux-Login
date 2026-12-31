package com.plux.login;

import com.plux.login.security.Base32;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public class TOTPManager {
    private static final int TOTP_LENGTH = 6;
    private static final long TIME_STEP = 30000;
    private static final String HMAC_ALGORITHM = "HmacSHA1";

    public String generateSecret() {
        SecureRandom random = new SecureRandom();
        byte[] secret = new byte[20];
        random.nextBytes(secret);
        return Base32.encode(secret);
    }

    public String generateQRCodeURL(String playerName, String secret, String issuer) {
        String label = urlEncode(playerName == null ? "" : playerName);
        String parameters = "secret=" + urlEncode(secret == null ? "" : secret)
                + "&issuer=" + urlEncode(issuer == null ? "" : issuer);
        return "otpauth://totp/" + label + "?" + parameters;
    }

    public String generateTOTP(String secret) {
        return generateTOTP(secret, System.currentTimeMillis());
    }

    public String generateTOTP(String secret, long timestamp) {
        byte[] secretBytes = Base32.decode(secret);
        if (secretBytes.length == 0) {
            throw new IllegalArgumentException("secret must not be empty");
        }
        long timeCounter = Math.floorDiv(timestamp, TIME_STEP);
        byte[] timeBytes = ByteBuffer.allocate(8).putLong(timeCounter).array();

        try {
            byte[] hmacResult = hmac(secretBytes, timeBytes);
            int offset = hmacResult[hmacResult.length - 1] & 0x0F;
            int binary = ((hmacResult[offset] & 0x7F) << 24) |
                         ((hmacResult[offset + 1] & 0xFF) << 16) |
                         ((hmacResult[offset + 2] & 0xFF) << 8) |
                         (hmacResult[offset + 3] & 0xFF);
            return String.format(Locale.ROOT, "%06d", binary % 1000000);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("Failed to generate TOTP", e);
        }
    }

    public long verifyTOTPStep(String secret, String code, long timestamp) {
        if (secret == null || code == null || code.length() != TOTP_LENGTH || !isAsciiDigits(code)) {
            return -1L;
        }
        try {
            long currentStep = Math.floorDiv(timestamp, TIME_STEP);
            String currentCode = generateTOTP(secret, timestamp);
            String previousCode = generateTOTP(secret, (currentStep - 1) * TIME_STEP);
            String nextCode = generateTOTP(secret, (currentStep + 1) * TIME_STEP);
            byte[] candidate = code.getBytes(StandardCharsets.US_ASCII);
            boolean currentMatches = MessageDigest.isEqual(candidate,
                    currentCode.getBytes(StandardCharsets.US_ASCII));
            boolean previousMatches = MessageDigest.isEqual(candidate,
                    previousCode.getBytes(StandardCharsets.US_ASCII));
            boolean nextMatches = MessageDigest.isEqual(candidate,
                    nextCode.getBytes(StandardCharsets.US_ASCII));
            if (currentMatches) {
                return currentStep;
            }
            if (previousMatches) {
                return currentStep - 1;
            }
            if (nextMatches) {
                return currentStep + 1;
            }
            return -1L;
        } catch (RuntimeException e) {
            return -1L;
        }
    }

    public boolean verifyTOTP(String secret, String code) {
        return verifyTOTPStep(secret, code, System.currentTimeMillis()) >= 0;
    }

    private static byte[] hmac(byte[] secret, byte[] data)
            throws NoSuchAlgorithmException, InvalidKeyException {
        Mac hmac = Mac.getInstance(HMAC_ALGORITHM);
        SecretKeySpec keySpec = new SecretKeySpec(secret, HMAC_ALGORITHM);
        hmac.init(keySpec);
        return hmac.doFinal(data);
    }

    private static boolean isAsciiDigits(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static String urlEncode(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException("UTF-8 is not available", e);
        }
    }
}
