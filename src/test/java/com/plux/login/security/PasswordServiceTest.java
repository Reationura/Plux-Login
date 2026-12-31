package com.plux.login.security;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class PasswordServiceTest {
    private final PasswordService passwords = new PasswordService(10);

    @Test
    public void bcryptRoundTripAndVariantSupport() {
        String hash = passwords.hash("correct horse battery staple");
        assertTrue(hash.startsWith("$2a$10$"));
        assertTrue(passwords.verify("correct horse battery staple", hash).isSuccess());
        assertFalse(passwords.verify("wrong", hash).isSuccess());
        assertFalse(passwords.needsRehash(hash));

        String hash2b = "$2b" + hash.substring(3);
        String hash2y = "$2y" + hash.substring(3);
        assertTrue(passwords.verify("correct horse battery staple", hash2b).isSuccess());
        assertTrue(passwords.verify("correct horse battery staple", hash2y).isSuccess());
    }

    @Test
    public void bcryptCostIsClampedAndDifferentCostNeedsRehash() {
        assertTrue(new PasswordService(1).hash("secret").startsWith("$2a$10$"));
        assertTrue(new PasswordService(99).hash("secret").startsWith("$2a$14$"));

        PasswordService stronger = new PasswordService(11);
        PasswordService.Verification result = stronger.verify("secret", passwords.hash("secret"));
        assertTrue(result.isSuccess());
        assertTrue(result.needsRehash());
    }

    @Test
    public void verifiesLegacySha256() {
        String stored = "5e884898da28047151d0e56f8dc6292773603d0d6aabbdd62a11ef721d1542d8";
        PasswordService.Verification result = passwords.verify("password", stored);
        assertTrue(result.isSuccess());
        assertTrue(result.needsRehash());
        assertTrue(passwords.needsRehash(stored));
        assertFalse(passwords.verify("not password", stored).isSuccess());
    }

    @Test
    public void verifiesFixedAuthMeShaVector() {
        String stored = "$SHA$0123456789abcdef$7e540e0abc4a77e16f7d6b99d6ad30bf8b53000d50febf1abd8d8958a583a75e";
        PasswordService.Verification result = passwords.verify("password", stored);
        assertTrue(result.isSuccess());
        assertTrue(result.needsRehash());
        assertFalse(passwords.verify("Password", stored).isSuccess());
        assertFalse(passwords.verify("password", stored.substring(0, stored.length() - 1) + "0").isSuccess());
    }

    @Test
    public void verifiesFixedAuthMePbkdf2VectorAndRejectsExcessiveWork() {
        String stored = "pbkdf2_sha256$1000$salt$632c2812e46d4604102ba7618e9d6d7d2f8128f6266b4a03264d2a0460b7dcb3";
        PasswordService.Verification result = passwords.verify("password", stored);
        assertTrue(result.isSuccess());
        assertTrue(result.needsRehash());
        assertFalse(passwords.verify("wrong", stored).isSuccess());

        String excessive = stored.replace("1000", "1000001");
        assertFalse(passwords.verify("password", excessive).isSuccess());
        assertFalse(passwords.needsRehash(excessive));
    }

    @Test
    public void invalidInputFailsClosed() {
        assertFalse(passwords.verify(null, "anything").isSuccess());
        assertFalse(passwords.verify("password", null).isSuccess());
        assertFalse(passwords.verify("password", "").isSuccess());
        assertFalse(passwords.verify("password", "not-a-hash").isSuccess());
        assertFalse(passwords.verify("password", "$2a$10$broken").isSuccess());
        assertFalse(passwords.verify("password", "pbkdf2_sha256$0$salt$00").isSuccess());
        assertFalse(passwords.needsRehash(null));
        assertFalse(passwords.needsRehash("not-a-hash"));
    }

    @Test
    public void nullPasswordCannotBeHashed() {
        try {
            passwords.hash(null);
            fail("null password must be rejected");
        } catch (IllegalArgumentException expected) {
            assertNotNull(expected.getMessage());
        }
    }

    @Test
    public void equalValidBcryptHashVerifiesWithoutReturningPasswordMaterial() {
        String hash = passwords.hash("secret");
        PasswordService.Verification verification = passwords.verify("secret", hash);
        assertEquals(true, verification.isSuccess());
        assertEquals(false, verification.needsRehash());
    }

    @Test
    public void reloadableCostIsClampedAndTriggersRehash() {
        PasswordService service = new PasswordService(10);
        String oldHash = service.hash("secret");
        service.setBcryptCost(12);
        assertEquals(12, service.getBcryptCost());
        assertTrue(service.hash("secret").startsWith("$2a$12$"));
        PasswordService.Verification verification = service.verify("secret", oldHash);
        assertTrue(verification.isSuccess());
        assertTrue(verification.needsRehash());
        service.setBcryptCost(3);
        assertEquals(10, service.getBcryptCost());
        service.setBcryptCost(99);
        assertEquals(14, service.getBcryptCost());
    }
}
