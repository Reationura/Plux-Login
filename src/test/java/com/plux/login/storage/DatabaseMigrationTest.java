package com.plux.login.storage;

import com.plux.login.security.Base32;
import com.plux.login.security.FieldEncryptionService;
import com.plux.login.security.KeyManager;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Base64;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class DatabaseMigrationTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void migratesOldSqliteSchemaAndIsIdempotent() throws Exception {
        File dataFolder = temporary.newFolder("plugin");
        KeyManager keys = new KeyManager(dataFolder);
        keys.loadOrCreate();
        FieldEncryptionService encryption = new FieldEncryptionService(keys);
        File database = new File(temporary.getRoot(), "old.db");
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        UUID third = UUID.randomUUID();
        byte[] secretBytes = new byte[20];
        for (int i = 0; i < secretBytes.length; i++) secretBytes[i] = (byte) i;
        String legacySecret = Base64.getEncoder().encodeToString(secretBytes);

        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database.getPath())) {
            createOldTable(connection, first, second, third, legacySecret);
            DatabaseMigration migration = new DatabaseMigration(encryption, Logger.getLogger("migration-test"));
            migration.createSchema(connection);
            DatabaseMigration.MigrationResult result = migration.migrate(connection);
            migration.createIndexes(connection);
            assertEquals(3L, result.getTotal());
            assertEquals(1L, result.getEmailConflicts());
            assertEquals(1L, result.getQqConflicts());

            String firstEmail = value(connection, first, "email");
            String secondEmail = value(connection, second, "email");
            assertTrue(encryption.isEncrypted(firstEmail));
            assertTrue(encryption.isEncrypted(secondEmail));
            assertEquals("user@example.com", encryption.decrypt(first, "email", firstEmail));
            assertNull(value(connection, first, "email_lookup"));
            assertNull(value(connection, second, "email_lookup"));
            assertNull(value(connection, first, "qq_lookup"));
            assertNull(value(connection, second, "qq_lookup"));
            assertEquals(encryption.blindIndex("email", "carol@example.com"),
                    value(connection, third, "email_lookup"));
            assertEquals(Base32.encode(secretBytes),
                    encryption.decrypt(first, "totp_secret", value(connection, first, "totp_secret")));

            String firstTotp = value(connection, first, "totp_secret");
            DatabaseMigration.MigrationResult secondRun = migration.migrate(connection);
            assertEquals(0L, secondRun.getChanged());
            assertEquals(firstEmail, value(connection, first, "email"));
            assertEquals(firstTotp, value(connection, first, "totp_secret"));
            assertEquals(0L, scalar(connection, "SELECT COUNT(*) FROM players WHERE "
                    + "email NOT LIKE 'PLX1:%' OR qq NOT LIKE 'PLX1:%' OR totp_secret NOT LIKE 'PLX1:%'"));

            boolean uniqueRejected = false;
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE players SET email_lookup = ? WHERE uuid = ?")) {
                statement.setString(1, value(connection, third, "email_lookup"));
                statement.setString(2, second.toString());
                statement.executeUpdate();
            } catch (SQLException expected) {
                uniqueRejected = true;
            }
            assertTrue("unique email lookup index must reject duplicates", uniqueRejected);
        }

        Path backup = DatabaseMigration.backupSqlite(dataFolder, database);
        assertNotNull(backup);
        assertTrue(Files.isRegularFile(backup.resolve("old.db")));
        assertTrue(Files.isRegularFile(backup.resolve("security/keys.yml")));
    }

    private void createOldTable(Connection connection, UUID first, UUID second, UUID third,
                                String legacySecret) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE players (uuid VARCHAR(36) PRIMARY KEY, "
                    + "username VARCHAR(16) NOT NULL, password_hash VARCHAR(255) NOT NULL, "
                    + "email VARCHAR(255), qq VARCHAR(20), totp_secret VARCHAR(255), "
                    + "last_login BIGINT DEFAULT 0, register_time BIGINT DEFAULT 0)");
        }
        insertOld(connection, first, "Alice", "User@Example.com", "10001", legacySecret);
        insertOld(connection, second, "Bob", "user@example.com", "10001", "JBSWY3DPEHPK3PXP");
        insertOld(connection, third, "Carol", "carol@example.com", "10003", null);
    }

    private void insertOld(Connection connection, UUID uuid, String username, String email,
                           String qq, String totp) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("INSERT INTO players "
                + "(uuid, username, password_hash, email, qq, totp_secret, last_login, register_time) "
                + "VALUES (?, ?, ?, ?, ?, ?, 0, 0)")) {
            statement.setString(1, uuid.toString());
            statement.setString(2, username);
            statement.setString(3, "hash");
            statement.setString(4, email);
            statement.setString(5, qq);
            statement.setString(6, totp);
            statement.executeUpdate();
        }
    }

    private String value(Connection connection, UUID uuid, String column) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT " + column + " FROM players WHERE uuid = ?")) {
            statement.setString(1, uuid.toString());
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                return result.getString(1);
            }
        }
    }

    private long scalar(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            assertTrue(result.next());
            return result.getLong(1);
        }
    }
}
