package com.plux.login.storage;

import com.plux.login.security.Base32;
import com.plux.login.security.FieldEncryptionService;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

/** Schema and one-way field migration shared by SQLite and MySQL. */
public final class DatabaseMigration {
    private static final int QUERY_TIMEOUT_SECONDS = 60;
    private static final int BATCH_SIZE = 256;
    private static final DateTimeFormatter BACKUP_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS", Locale.ROOT);

    private final FieldEncryptionService encryption;
    private final Logger logger;

    public DatabaseMigration(FieldEncryptionService encryption, Logger logger) {
        if (encryption == null) throw new IllegalArgumentException("encryption must not be null");
        this.encryption = encryption;
        this.logger = logger;
    }

    /** Copies files before SQLite is opened. Returns null when there was nothing to copy. */
    public static Path backupSqlite(File dataFolder, File databaseFile) throws IOException {
        Path database = databaseFile.toPath();
        Path keys = new File(new File(dataFolder, "security"), "keys.yml").toPath();
        boolean hasDatabase = Files.isRegularFile(database);
        boolean hasKeys = Files.isRegularFile(keys);
        if (!hasDatabase && !hasKeys) return null;

        Path backup = new File(new File(dataFolder, "backups"),
                "migration-" + BACKUP_TIME.format(LocalDateTime.now())).toPath();
        Files.createDirectories(backup);
        if (hasDatabase) {
            Files.copy(database, backup.resolve(databaseFile.getName()), StandardCopyOption.COPY_ATTRIBUTES);
            copyIfPresent(database.resolveSibling(databaseFile.getName() + "-wal"),
                    backup.resolve(databaseFile.getName() + "-wal"));
            copyIfPresent(database.resolveSibling(databaseFile.getName() + "-shm"),
                    backup.resolve(databaseFile.getName() + "-shm"));
        }
        if (hasKeys) {
            Path keyBackup = backup.resolve("security").resolve("keys.yml");
            Files.createDirectories(keyBackup.getParent());
            Files.copy(keys, keyBackup, StandardCopyOption.COPY_ATTRIBUTES);
        }
        return backup;
    }

    private static void copyIfPresent(Path source, Path target) throws IOException {
        if (Files.isRegularFile(source)) {
            Files.copy(source, target, StandardCopyOption.COPY_ATTRIBUTES);
        }
    }

    public void createSchema(Connection connection) throws SQLException {
        String players = "CREATE TABLE IF NOT EXISTS players ("
                + "uuid VARCHAR(36) PRIMARY KEY, "
                + "username VARCHAR(16) NOT NULL, "
                + "password_hash VARCHAR(255) NOT NULL, "
                + "email VARCHAR(512), "
                + "qq VARCHAR(512), "
                + "totp_secret VARCHAR(512), "
                + "last_login BIGINT DEFAULT 0, "
                + "register_time BIGINT DEFAULT 0, "
                + "credential_version BIGINT NOT NULL DEFAULT 0, "
                + "revision BIGINT NOT NULL DEFAULT 0, "
                + "totp_last_step BIGINT NOT NULL DEFAULT -1, "
                + "email_lookup VARCHAR(64), "
                + "qq_lookup VARCHAR(64))";
        String metadata = "CREATE TABLE IF NOT EXISTS schema_meta ("
                + "meta_key VARCHAR(64) PRIMARY KEY, "
                + "meta_value VARCHAR(255) NOT NULL)";
        try (Statement statement = connection.createStatement()) {
            statement.execute(players);
            statement.execute(metadata);
        }

        Map<String, Integer> columns = columns(connection, "players");
        Map<String, String> additions = new LinkedHashMap<>();
        additions.put("credential_version", "BIGINT NOT NULL DEFAULT 0");
        additions.put("revision", "BIGINT NOT NULL DEFAULT 0");
        additions.put("totp_last_step", "BIGINT NOT NULL DEFAULT -1");
        additions.put("email_lookup", "VARCHAR(64)");
        additions.put("qq_lookup", "VARCHAR(64)");
        for (Map.Entry<String, String> addition : additions.entrySet()) {
            if (!columns.containsKey(addition.getKey())) {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("ALTER TABLE players ADD COLUMN "
                            + addition.getKey() + " " + addition.getValue());
                }
            }
        }

        DatabaseMetaData meta = connection.getMetaData();
        if (meta.getDatabaseProductName().toLowerCase(Locale.ROOT).contains("mysql")) {
            widenEncryptedColumn(connection, columns, "email");
            widenEncryptedColumn(connection, columns, "qq");
            widenEncryptedColumn(connection, columns, "totp_secret");
        }
    }

    private void widenEncryptedColumn(Connection connection, Map<String, Integer> columns,
                                      String column) throws SQLException {
        Integer size = columns.get(column);
        if (size != null && size > 0 && size < 512) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE players MODIFY COLUMN " + column + " VARCHAR(512) NULL");
            }
        }
    }

    private Map<String, Integer> columns(Connection connection, String table) throws SQLException {
        Map<String, Integer> result = new HashMap<>();
        String[] variants = {table, table.toUpperCase(Locale.ROOT), table.toLowerCase(Locale.ROOT)};
        DatabaseMetaData metadata = connection.getMetaData();
        for (String variant : variants) {
            try (ResultSet rows = metadata.getColumns(connection.getCatalog(), null, variant, null)) {
                while (rows.next()) {
                    result.put(rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT),
                            rows.getInt("COLUMN_SIZE"));
                }
            }
            if (!result.isEmpty()) break;
        }
        return result;
    }

    /** Encrypts fields transactionally. Conflicting values retain ciphertext but receive a NULL lookup. */
    public MigrationResult migrate(Connection connection) throws SQLException {
        boolean originalAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        long total = 0L;
        long processed = 0L;
        long changed = 0L;
        try {
            total = count(connection, "SELECT COUNT(*) FROM players");
            // 已迁移且无明文的数据库跳过全表重写：仍做有界解密抽样来确认密钥有效，
            // 这样既保留启动期的密钥校验语义，又避免每次开服都产生 O(n) 的 UPDATE。
            if (isFullyMigrated(connection) && plaintextRows(connection) == 0L) {
                verifySampleDecrypt(connection);
                connection.commit();
                return new MigrationResult(total, 0L, 0L, 0L, 0L);
            }
            Map<String, UUID> emailOwners = new HashMap<>();
            Map<String, UUID> qqOwners = new HashMap<>();
            Set<String> duplicateEmails = new HashSet<>();
            Set<String> duplicateQq = new HashSet<>();
            String lastUuid = "";

            while (true) {
                Map<UUID, MigrationRow> batch = readBatch(connection, lastUuid);
                if (batch.isEmpty()) break;
                for (MigrationRow row : batch.values()) {
                    UUID uuid = row.uuid;
                    String email = prepareEmail(uuid, row.email);
                    String qq = prepareQq(uuid, row.qq);
                    String totp = prepareTotp(uuid, row.totp);
                    String emailLookup = lookupEmail(uuid, email);
                    String qqLookup = lookupQq(uuid, qq);

                    try (PreparedStatement update = prepare(connection,
                            "UPDATE players SET email = ?, qq = ?, totp_secret = ?, "
                                    + "email_lookup = NULL, qq_lookup = NULL WHERE uuid = ?")) {
                        update.setString(1, email);
                        update.setString(2, qq);
                        update.setString(3, totp);
                        update.setString(4, uuid.toString());
                        if (update.executeUpdate() != 1) {
                            throw new SQLException("Migration row disappeared for UUID " + uuid);
                        }
                    }
                    if (!same(row.email, email) || !same(row.qq, qq) || !same(row.totp, totp)) changed++;
                    collectOwner(emailOwners, duplicateEmails, emailLookup, uuid, "邮箱");
                    collectOwner(qqOwners, duplicateQq, qqLookup, uuid, "QQ");
                    processed++;
                    lastUuid = row.uuid.toString();
                }
            }

            long emailIndexes = restoreUniqueLookups(connection, emailOwners, duplicateEmails, "email_lookup");
            long qqIndexes = restoreUniqueLookups(connection, qqOwners, duplicateQq, "qq_lookup");
            if (processed != total || count(connection, "SELECT COUNT(*) FROM players") != total) {
                throw new SQLException("Player count changed during field migration");
            }
            long plaintext = plaintextRows(connection);
            if (plaintext != 0L) {
                throw new SQLException("Field migration verification found " + plaintext + " plaintext rows");
            }
            putMetadata(connection, "schema_version", "2");
            putMetadata(connection, "field_encryption_version", "1");
            connection.commit();
            return new MigrationResult(total, changed, duplicateEmails.size(), duplicateQq.size(),
                    emailIndexes + qqIndexes);
        } catch (SQLException | RuntimeException error) {
            try {
                connection.rollback();
            } catch (SQLException rollback) {
                error.addSuppressed(rollback);
            }
            throw error;
        } finally {
            connection.setAutoCommit(originalAutoCommit);
        }
    }

    private String prepareEmail(UUID uuid, String stored) {
        if (stored == null || stored.isEmpty()) return null;
        if (encryption.isEncrypted(stored)) {
            encryption.decrypt(uuid, "email", stored);
            return stored;
        }
        return encryption.encrypt(uuid, "email", FieldEncryptionService.normalizeEmail(stored));
    }

    private String prepareQq(UUID uuid, String stored) {
        if (stored == null || stored.isEmpty()) return null;
        if (encryption.isEncrypted(stored)) {
            encryption.decrypt(uuid, "qq", stored);
            return stored;
        }
        return encryption.encrypt(uuid, "qq", FieldEncryptionService.normalizeQQ(stored));
    }

    private String prepareTotp(UUID uuid, String stored) {
        if (stored == null || stored.isEmpty()) return null;
        if (encryption.isEncrypted(stored)) {
            encryption.decrypt(uuid, "totp_secret", stored);
            return stored;
        }
        return encryption.encrypt(uuid, "totp_secret", normalizeTotp(stored));
    }

    /** Converts old 20-byte Base64 secrets, otherwise normalizes unpadded Base32. */
    public static String normalizeTotp(String stored) {
        String clean = stored == null ? "" : stored.replaceAll("\\s+", "");
        if (clean.matches("[A-Za-z0-9+/]+={0,2}") && (clean.length() & 3) == 0) {
            try {
                byte[] decoded = Base64.getDecoder().decode(clean);
                if (decoded.length == 20) return Base32.encode(decoded);
            } catch (IllegalArgumentException ignored) {
                // Not legacy Base64; retain the value for normal TOTP validation.
            }
        }
        while (clean.endsWith("=")) clean = clean.substring(0, clean.length() - 1);
        return clean.toUpperCase(Locale.ROOT);
    }

    private String lookupEmail(UUID uuid, String prepared) {
        String plain = encryption.decrypt(uuid, "email", prepared);
        String normalized = FieldEncryptionService.normalizeEmail(plain);
        return normalized == null ? null : encryption.blindIndex("email", normalized);
    }

    private String lookupQq(UUID uuid, String prepared) {
        String plain = encryption.decrypt(uuid, "qq", prepared);
        String normalized = FieldEncryptionService.normalizeQQ(plain);
        return normalized == null ? null : encryption.blindIndex("qq", normalized);
    }

    private void collectOwner(Map<String, UUID> owners, Set<String> duplicates,
                              String lookup, UUID uuid, String label) {
        if (lookup == null) return;
        UUID previous = owners.putIfAbsent(lookup, uuid);
        if (previous != null && !previous.equals(uuid) && duplicates.add(lookup)) {
            logger.warning(label + "绑定冲突：已保留各账号密文，但冲突记录的 lookup 将置为 NULL（"
                    + previous + ", " + uuid + "）");
        }
    }

    private long restoreUniqueLookups(Connection connection, Map<String, UUID> owners,
                                      Set<String> duplicates, String column) throws SQLException {
        long restored = 0L;
        String sql = "UPDATE players SET " + column + " = ? WHERE uuid = ?";
        try (PreparedStatement statement = prepare(connection, sql)) {
            for (Map.Entry<String, UUID> entry : owners.entrySet()) {
                if (duplicates.contains(entry.getKey())) continue;
                statement.setString(1, entry.getKey());
                statement.setString(2, entry.getValue().toString());
                if (statement.executeUpdate() != 1) {
                    throw new SQLException("Unable to restore lookup for UUID " + entry.getValue());
                }
                restored++;
            }
        }
        return restored;
    }

    private Map<UUID, MigrationRow> readBatch(Connection connection, String after) throws SQLException {
        Map<UUID, MigrationRow> rows = new LinkedHashMap<>();
        String sql = "SELECT uuid, email, qq, totp_secret FROM players WHERE uuid > ? "
                + "ORDER BY uuid LIMIT ?";
        try (PreparedStatement statement = prepare(connection, sql)) {
            statement.setString(1, after);
            statement.setInt(2, BATCH_SIZE);
            statement.setFetchSize(BATCH_SIZE);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    UUID uuid = UUID.fromString(result.getString("uuid"));
                    rows.put(uuid, new MigrationRow(uuid, result.getString("email"),
                            result.getString("qq"), result.getString("totp_secret")));
                }
            }
        }
        return rows;
    }

    private String readMetadata(Connection connection, String key) throws SQLException {
        try (PreparedStatement statement = prepare(connection,
                "SELECT meta_value FROM schema_meta WHERE meta_key = ?")) {
            statement.setString(1, key);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getString(1) : null;
            }
        }
    }

    private boolean isFullyMigrated(Connection connection) throws SQLException {
        return "2".equals(readMetadata(connection, "schema_version"))
                && "1".equals(readMetadata(connection, "field_encryption_version"));
    }

    private long plaintextRows(Connection connection) throws SQLException {
        return count(connection, "SELECT COUNT(*) FROM players WHERE "
                + "(email IS NOT NULL AND email <> '' AND email NOT LIKE 'PLX1:%') OR "
                + "(qq IS NOT NULL AND qq <> '' AND qq NOT LIKE 'PLX1:%') OR "
                + "(totp_secret IS NOT NULL AND totp_secret <> '' AND totp_secret NOT LIKE 'PLX1:%')");
    }

    /** 抽样解密已迁移数据以确认当前密钥仍有效；失败会抛出并中止启动。 */
    private void verifySampleDecrypt(Connection connection) throws SQLException {
        String sql = "SELECT uuid, email, qq, totp_secret FROM players WHERE "
                + "(email IS NOT NULL AND email <> '') OR (qq IS NOT NULL AND qq <> '') "
                + "OR (totp_secret IS NOT NULL AND totp_secret <> '') LIMIT 32";
        try (PreparedStatement statement = prepare(connection, sql);
             ResultSet result = statement.executeQuery()) {
            while (result.next()) {
                UUID uuid = UUID.fromString(result.getString("uuid"));
                decryptIfEncrypted(uuid, "email", result.getString("email"));
                decryptIfEncrypted(uuid, "qq", result.getString("qq"));
                decryptIfEncrypted(uuid, "totp_secret", result.getString("totp_secret"));
            }
        } catch (RuntimeException error) {
            throw new SQLException("已迁移数据无法用当前密钥解密，请检查 security/keys.yml 是否与数据库匹配", error);
        }
    }

    private void decryptIfEncrypted(UUID uuid, String field, String value) {
        if (value != null && encryption.isEncrypted(value)) encryption.decrypt(uuid, field, value);
    }

    private long count(Connection connection, String sql) throws SQLException {
        try (PreparedStatement statement = prepare(connection, sql);
             ResultSet result = statement.executeQuery()) {
            if (!result.next()) throw new SQLException("Count query returned no row");
            return result.getLong(1);
        }
    }

    private void putMetadata(Connection connection, String key, String value) throws SQLException {
        int updated;
        try (PreparedStatement statement = prepare(connection,
                "UPDATE schema_meta SET meta_value = ? WHERE meta_key = ?")) {
            statement.setString(1, value);
            statement.setString(2, key);
            updated = statement.executeUpdate();
        }
        if (updated == 0) {
            try (PreparedStatement statement = prepare(connection,
                    "INSERT INTO schema_meta (meta_key, meta_value) VALUES (?, ?)")) {
                statement.setString(1, key);
                statement.setString(2, value);
                statement.executeUpdate();
            }
        }
    }

    public void createIndexes(Connection connection) throws SQLException {
        createIndex(connection, "idx_players_username", false, "username");
        createIndex(connection, "idx_players_email_lookup", true, "email_lookup");
        createIndex(connection, "idx_players_qq_lookup", true, "qq_lookup");
    }

    private void createIndex(Connection connection, String name, boolean unique,
                             String column) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        boolean found = false;
        String[] variants = {"players", "PLAYERS"};
        for (String table : variants) {
            try (ResultSet indexes = metadata.getIndexInfo(connection.getCatalog(), null, table, false, false)) {
                while (indexes.next()) {
                    if (name.equalsIgnoreCase(indexes.getString("INDEX_NAME"))) {
                        found = true;
                        if (unique && !indexes.getBoolean("NON_UNIQUE")) break;
                        if (unique) throw new SQLException("Existing index is not unique: " + name);
                    }
                }
            }
            if (found) break;
        }
        if (found) return;
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE " + (unique ? "UNIQUE " : "") + "INDEX " + name
                    + " ON players (" + column + ")");
        }
    }

    private static PreparedStatement prepare(Connection connection, String sql) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        return statement;
    }

    private static boolean same(Object left, Object right) {
        return left == null ? right == null : left.equals(right);
    }

    private static final class MigrationRow {
        private final UUID uuid;
        private final String email;
        private final String qq;
        private final String totp;

        private MigrationRow(UUID uuid, String email, String qq, String totp) {
            this.uuid = uuid;
            this.email = email;
            this.qq = qq;
            this.totp = totp;
        }
    }

    public static final class MigrationResult {
        private final long total;
        private final long changed;
        private final long emailConflicts;
        private final long qqConflicts;
        private final long restoredLookups;

        private MigrationResult(long total, long changed, long emailConflicts,
                                long qqConflicts, long restoredLookups) {
            this.total = total;
            this.changed = changed;
            this.emailConflicts = emailConflicts;
            this.qqConflicts = qqConflicts;
            this.restoredLookups = restoredLookups;
        }

        public long getTotal() { return total; }
        public long getChanged() { return changed; }
        public long getEmailConflicts() { return emailConflicts; }
        public long getQqConflicts() { return qqConflicts; }
        public long getRestoredLookups() { return restoredLookups; }
    }
}
