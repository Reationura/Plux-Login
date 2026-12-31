package com.plux.login.security;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.Properties;
import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class FieldEncryptionServiceTest {
    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    private File dataFolder;
    private FieldEncryptionService service;
    private UUID owner;

    @Before
    public void setUp() throws Exception {
        dataFolder = temporary.newFolder("plugin");
        KeyManager keys = new KeyManager(dataFolder);
        keys.loadOrCreate();
        service = new FieldEncryptionService(keys);
        owner = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");
    }

    @Test
    public void encryptsDecryptsAndUsesFreshIv() {
        String first = service.encrypt(owner, "email", "player@example.com");
        String second = service.encrypt(owner, "email", "player@example.com");
        assertNotNull(first);
        assertTrue(first.startsWith("PLX1:" + service.getKeyId() + ":"));
        assertFalse(first.equals(second));
        assertFalse(first.split(":")[2].equals(second.split(":")[2]));
        assertEquals("player@example.com", service.decrypt(owner, "email", first));
        assertEquals("player@example.com", service.decrypt(owner, "email", second));
        assertEquals(first, service.encrypt(owner, "email", first));
        assertTrue(service.isEncrypted(first));
        assertFalse(service.isEncrypted("player@example.com"));
    }

    @Test
    public void legacyAndEmptyValuesRemainMigrationFriendly() {
        assertEquals("legacy-plain", service.decrypt(owner, "email", "legacy-plain"));
        assertNull(service.decrypt(owner, "email", null));
        assertNull(service.decrypt(owner, "email", ""));
        assertNull(service.encrypt(owner, "email", null));
        assertNull(service.encrypt(owner, "email", ""));
        assertNull(service.blindIndex("email", null));
        assertNull(service.blindIndex("email", ""));
    }

    @Test
    public void alteredCiphertextFailsAuthentication() {
        String encrypted = service.encrypt(owner, "email", "private@example.com");
        String altered = alterFinalCiphertextByte(encrypted);
        try {
            service.decrypt(owner, "email", altered);
            fail("altered ciphertext must not decrypt");
        } catch (IllegalStateException expected) {
            // Expected.
        }
    }

    @Test
    public void aadBindsOwnerAndField() {
        String encrypted = service.encrypt(owner, "email", "private@example.com");
        assertDecryptionFails(UUID.randomUUID(), "email", encrypted);
        assertDecryptionFails(owner, "qq", encrypted);
    }

    @Test
    public void malformedEnvelopeAndWrongKeyFailClosed() throws Exception {
        assertDecryptionFails(owner, "email", "PLX1:broken");

        String encrypted = service.encrypt(owner, "email", "private@example.com");
        KeyManager otherKeys = new KeyManager(temporary.newFolder("other-plugin"));
        otherKeys.loadOrCreate();
        FieldEncryptionService otherService = new FieldEncryptionService(otherKeys);
        assertDecryptionFails(otherService, owner, "email", encrypted);
    }

    @Test
    public void keyFileIsReusedAndCanaryTamperingIsNotRecreated() throws Exception {
        String encrypted = service.encrypt(owner, "email", "private@example.com");
        String keyId = service.getKeyId();
        KeyManager reloaded = new KeyManager(dataFolder);
        reloaded.loadOrCreate();
        assertEquals(keyId, reloaded.getKeyId());
        assertEquals("private@example.com",
                new FieldEncryptionService(reloaded).decrypt(owner, "email", encrypted));

        File keyFile = new File(new File(dataFolder, "security"), "keys.yml");
        Properties properties = new Properties();
        FileInputStream input = new FileInputStream(keyFile);
        try {
            properties.load(input);
        } finally {
            input.close();
        }
        properties.setProperty("canary", Base64.getEncoder().encodeToString(new byte[32]));
        FileOutputStream output = new FileOutputStream(keyFile);
        try {
            properties.store(output, null);
        } finally {
            output.close();
        }

        try {
            new KeyManager(dataFolder).loadOrCreate();
            fail("a bad canary must not trigger key recreation");
        } catch (GeneralSecurityException expected) {
            // Expected.
        }
    }

    @Test
    public void blindIndexesUseNormalizationAndDomainSeparation() {
        String normalizedEmail = FieldEncryptionService.normalizeEmail(" Player@Example.COM ");
        assertEquals("player@example.com", normalizedEmail);
        assertEquals("123456789", FieldEncryptionService.normalizeQQ(" 123456789 "));
        assertNull(FieldEncryptionService.normalizeEmail("  "));
        assertNull(FieldEncryptionService.normalizeQQ(null));

        String emailIndex = service.blindIndex("email", normalizedEmail);
        assertEquals(emailIndex, service.blindIndex("email", "player@example.com"));
        assertFalse(emailIndex.equals(service.blindIndex("email", "other@example.com")));
        assertFalse(emailIndex.equals(service.blindIndex("qq", normalizedEmail)));
        assertTrue(emailIndex.matches("[0-9a-f]{64}"));
    }

    private void assertDecryptionFails(UUID differentOwner, String field, String encrypted) {
        assertDecryptionFails(service, differentOwner, field, encrypted);
    }

    private static void assertDecryptionFails(FieldEncryptionService target, UUID targetOwner,
                                               String field, String encrypted) {
        try {
            target.decrypt(targetOwner, field, encrypted);
            fail("decryption should fail");
        } catch (IllegalStateException expected) {
            // Expected.
        }
    }

    private static String alterFinalCiphertextByte(String encrypted) {
        String[] parts = encrypted.split(":");
        byte[] ciphertext = Base64.getDecoder().decode(parts[3]);
        ciphertext[ciphertext.length - 1] ^= 1;
        return parts[0] + ":" + parts[1] + ":" + parts[2] + ":"
                + Base64.getEncoder().encodeToString(ciphertext);
    }
}
