package com.plux.login.security;

import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Properties;

public final class KeyManager {
    private static final Object FILE_LOCK = new Object();
    private static final String VERSION = "1";
    private static final String CANARY_PURPOSE = "PluxLogin:key-canary:v1:";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final File securityFolder;
    private final File keyFile;
    private String keyId;
    private SecretKey dataKey;
    private SecretKey hmacKey;

    public KeyManager(File pluginDataFolder) {
        if (pluginDataFolder == null) {
            throw new IllegalArgumentException("pluginDataFolder must not be null");
        }
        this.securityFolder = new File(pluginDataFolder, "security");
        this.keyFile = new File(securityFolder, "keys.yml");
    }

    public void loadOrCreate() throws IOException, GeneralSecurityException {
        synchronized (FILE_LOCK) {
            if (keyFile.isFile()) {
                load();
                return;
            }
            if (keyFile.exists()) {
                throw new IOException("Key path is not a regular file: " + keyFile);
            }
            Files.createDirectories(securityFolder.toPath());
            if (keyFile.exists()) {
                load();
                return;
            }
            create();
        }
    }

    public String getKeyId() {
        ensureLoaded();
        return keyId;
    }

    SecretKey dataKey() {
        ensureLoaded();
        return dataKey;
    }

    SecretKey hmacKey() {
        ensureLoaded();
        return hmacKey;
    }

    private void create() throws IOException, GeneralSecurityException {
        byte[] newDataKey = randomBytes(32);
        byte[] newHmacKey = randomBytes(32);
        String newKeyId = hex(randomBytes(16));
        Properties properties = new Properties();
        properties.setProperty("version", VERSION);
        properties.setProperty("activeKeyId", newKeyId);
        properties.setProperty("created", Instant.now().toString());
        properties.setProperty("dataKey", Base64.getEncoder().encodeToString(newDataKey));
        properties.setProperty("hmacKey", Base64.getEncoder().encodeToString(newHmacKey));
        properties.setProperty("canary", Base64.getEncoder().encodeToString(
                canary(newHmacKey, newKeyId)));

        Path temporary = Files.createTempFile(securityFolder.toPath(), "keys.yml.", ".tmp");
        boolean moved = false;
        try {
            restrictPermissions(temporary.toFile());
            OutputStream output = new FileOutputStream(temporary.toFile());
            try {
                properties.store(output, "PluxLogin security keys - keep this file private");
                output.flush();
                ((FileOutputStream) output).getFD().sync();
            } finally {
                output.close();
            }
            Files.move(temporary, keyFile.toPath(), StandardCopyOption.ATOMIC_MOVE);
            moved = true;
        } finally {
            if (!moved) {
                Files.deleteIfExists(temporary);
            }
        }
        restrictPermissions(keyFile);
        load();
    }

    private void load() throws IOException, GeneralSecurityException {
        Properties properties = new Properties();
        InputStream input = new FileInputStream(keyFile);
        try {
            properties.load(input);
        } finally {
            input.close();
        }

        String loadedKeyId = required(properties, "activeKeyId");
        String created = required(properties, "created");
        if (!VERSION.equals(required(properties, "version")) || created.isEmpty()
                || !loadedKeyId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new GeneralSecurityException("Invalid key file metadata");
        }

        byte[] dataBytes;
        byte[] hmacBytes;
        byte[] storedCanary;
        try {
            dataBytes = Base64.getDecoder().decode(required(properties, "dataKey"));
            hmacBytes = Base64.getDecoder().decode(required(properties, "hmacKey"));
            storedCanary = Base64.getDecoder().decode(required(properties, "canary"));
        } catch (IllegalArgumentException e) {
            throw new GeneralSecurityException("Invalid Base64 value in key file", e);
        }
        if (dataBytes.length != 32 || hmacBytes.length != 32) {
            throw new GeneralSecurityException("Invalid key length");
        }
        byte[] expectedCanary = canary(hmacBytes, loadedKeyId);
        if (!MessageDigest.isEqual(expectedCanary, storedCanary)) {
            throw new GeneralSecurityException("Key canary verification failed");
        }

        keyId = loadedKeyId;
        dataKey = new SecretKeySpec(dataBytes, "AES");
        hmacKey = new SecretKeySpec(hmacBytes, "HmacSHA256");
        restrictPermissions(keyFile);
    }

    private static String required(Properties properties, String name) throws GeneralSecurityException {
        String value = properties.getProperty(name);
        if (value == null || value.isEmpty()) {
            throw new GeneralSecurityException("Missing key file property: " + name);
        }
        return value;
    }

    private static byte[] canary(byte[] hmacKey, String keyId) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
        return mac.doFinal((CANARY_PURPOSE + keyId).getBytes(StandardCharsets.UTF_8));
    }

    private void ensureLoaded() {
        if (keyId == null || dataKey == null || hmacKey == null) {
            throw new IllegalStateException("Keys have not been loaded");
        }
    }

    private static byte[] randomBytes(int length) {
        byte[] result = new byte[length];
        RANDOM.nextBytes(result);
        return result;
    }

    private static String hex(byte[] bytes) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] result = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xFF;
            result[i * 2] = digits[value >>> 4];
            result[i * 2 + 1] = digits[value & 0x0F];
        }
        return new String(result);
    }

    private static void restrictPermissions(File file) {
        try {
            Files.setPosixFilePermissions(file.toPath(),
                    PosixFilePermissions.fromString("rw-------"));
            return;
        } catch (UnsupportedOperationException | IOException ignored) {
            // Fall through to the best-effort java.io permission API.
        }
        file.setExecutable(false, false);
        file.setReadable(false, false);
        file.setWritable(false, false);
        file.setReadable(true, true);
        file.setWritable(true, true);
    }
}
