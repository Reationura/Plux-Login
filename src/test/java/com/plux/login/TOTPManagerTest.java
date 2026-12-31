package com.plux.login;

import com.plux.login.security.Base32;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TOTPManagerTest {
    private static final String RFC_SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";
    private final TOTPManager totp = new TOTPManager();

    @Test
    public void rfc6238Sha1VectorsAdaptedToSixDigits() {
        assertEquals("287082", totp.generateTOTP(RFC_SECRET, 59_000L));
        assertEquals("081804", totp.generateTOTP(RFC_SECRET, 1_111_111_109_000L));
        assertEquals("050471", totp.generateTOTP(RFC_SECRET, 1_111_111_111_000L));
        assertEquals("005924", totp.generateTOTP(RFC_SECRET, 1_234_567_890_000L));
        assertEquals("279037", totp.generateTOTP(RFC_SECRET, 2_000_000_000_000L));
        assertEquals("353130", totp.generateTOTP(RFC_SECRET, 20_000_000_000_000L));
    }

    @Test
    public void generatedSecretIsUnpaddedBase32() {
        String secret = totp.generateSecret();
        assertTrue(secret.matches("[A-Z2-7]{32}"));
        assertEquals(20, Base32.decode(secret).length);
    }

    @Test
    public void verifiesCurrentPreviousAndNextStepOnly() {
        long timestamp = 59_000L;
        String current = totp.generateTOTP(RFC_SECRET, timestamp);
        String previous = totp.generateTOTP(RFC_SECRET, 29_000L);
        String next = totp.generateTOTP(RFC_SECRET, 89_000L);
        String outsideWindow = totp.generateTOTP(RFC_SECRET, 119_000L);

        assertEquals(1L, totp.verifyTOTPStep(RFC_SECRET, current, timestamp));
        assertEquals(0L, totp.verifyTOTPStep(RFC_SECRET, previous, timestamp));
        assertEquals(2L, totp.verifyTOTPStep(RFC_SECRET, next, timestamp));
        assertEquals(-1L, totp.verifyTOTPStep(RFC_SECRET, outsideWindow, timestamp));
        assertEquals(-1L, totp.verifyTOTPStep(RFC_SECRET, "12x456", timestamp));
        assertEquals(-1L, totp.verifyTOTPStep("not base32!", current, timestamp));
        assertEquals(-1L, totp.verifyTOTPStep(null, current, timestamp));
    }

    @Test
    public void booleanVerificationDelegatesToWindowVerification() {
        String secret = totp.generateSecret();
        String current = totp.generateTOTP(secret);
        assertTrue(totp.verifyTOTP(secret, current));
        assertFalse(totp.verifyTOTP(secret, "abcdef"));
        assertFalse(totp.verifyTOTP(secret, null));
    }

    @Test
    public void qrCodeUrlIsSelfContainedAndPercentEncoded() {
        assertEquals("otpauth://totp/Player%20Name?secret=ABC234&issuer=Plux%20%26%20Friends",
                totp.generateQRCodeURL("Player Name", "ABC234", "Plux & Friends"));
        assertFalse(totp.generateQRCodeURL("Player", "ABC234", "Issuer").startsWith("http"));
    }
}
