package com.plux.login;

import com.plux.login.security.FieldEncryptionService;
import com.plux.login.storage.DatabaseMigration;
import com.plux.login.storage.StorageException;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.File;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.logging.Level;

public class DatabaseManager {
    private static final int QUERY_TIMEOUT_SECONDS = 30;
    private static final String PLAYER_COLUMNS = "uuid, username, password_hash, email, qq, "
            + "totp_secret, last_login, register_time, credential_version, revision, totp_last_step";

    private final PluxLogin plugin;
    private HikariDataSource dataSource;
    private String dbType;

    public DatabaseManager(PluxLogin plugin) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.dbType = "sqlite";
    }

    /** Initialization failures are deliberately propagated so the plugin cannot start half-ready. */
    public void initialize() throws Exception {
        ConfigManager settings = plugin.getConfigManager();
        dbType = settings.getStorageType().trim().toLowerCase(Locale.ROOT);
        try {
            if ("mysql".equals(dbType)) {
                plugin.getLogger().warning("MySQL 不会由插件自动备份；升级和字段迁移前必须完成一致的外部数据库备份，并同时备份 security/keys.yml。");
                initMySQL(settings);
            } else if ("sqlite".equals(dbType)) {
                initSQLite(settings);
            } else {
                throw new IllegalArgumentException("不支持的数据库类型: " + dbType);
            }

            DatabaseMigration migration = new DatabaseMigration(plugin.getEncryptionService(), plugin.getLogger());
            try (Connection connection = getConnection()) {
                migration.createSchema(connection);
                DatabaseMigration.MigrationResult result = migration.migrate(connection);
                migration.createIndexes(connection);
                plugin.getLogger().info("数据库结构及字段加密迁移完成：玩家=" + result.getTotal()
                        + "，本次密文变化=" + result.getChanged()
                        + "，邮箱冲突=" + result.getEmailConflicts()
                        + "，QQ冲突=" + result.getQqConflicts());
            }
        } catch (Exception error) {
            if (dataSource != null) dataSource.close();
            dataSource = null;
            plugin.getLogger().log(Level.SEVERE, "数据库初始化/迁移失败，启动必须中止", error);
            throw error;
        }
    }

    private void initSQLite(ConfigManager settings) throws Exception {
        String configuredPath = settings.getSqlitePath();
        if (configuredPath == null || configuredPath.trim().isEmpty()) {
            throw new IllegalArgumentException("SQLite 路径不能为空");
        }
        File databaseFile = new File(configuredPath.trim()).getAbsoluteFile();
        File parent = databaseFile.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IllegalStateException("无法创建 SQLite 父目录: " + parent);
        }
        Path backup = DatabaseMigration.backupSqlite(plugin.getDataFolder(), databaseFile);
        if (backup != null) plugin.getLogger().info("SQLite 与密钥的迁移前备份已保存到 " + backup);

        HikariConfig config = new HikariConfig();
        config.setPoolName("PluxLogin-SQLite");
        config.setJdbcUrl("jdbc:sqlite:" + databaseFile.getPath());
        config.setMaximumPoolSize(1);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(30_000L);
        config.setIdleTimeout(0L);
        config.setMaxLifetime(0L);
        config.addDataSourceProperty("journal_mode", "WAL");
        config.addDataSourceProperty("synchronous", "NORMAL");
        config.addDataSourceProperty("foreign_keys", "true");
        config.addDataSourceProperty("busy_timeout", "30000");
        dataSource = new HikariDataSource(config);
    }

    private void initMySQL(ConfigManager settings) {
        String host = Objects.requireNonNull(settings.getMysqlHost(), "MySQL host");
        String database = Objects.requireNonNull(settings.getMysqlDatabase(), "MySQL database");
        boolean ssl = settings.isMysqlSsl();
        String jdbcUrl = "jdbc:mysql://" + host + ":" + settings.getMysqlPort() + "/" + database
                + "?useSSL=" + ssl + "&requireSSL=" + ssl
                + "&verifyServerCertificate=" + ssl + "&useUnicode=true&characterEncoding=UTF-8"
                + "&serverTimezone=UTC&rewriteBatchedStatements=true"
                + "&connectTimeout=10000&socketTimeout=30000";

        HikariConfig config = new HikariConfig();
        config.setPoolName("PluxLogin-MySQL");
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(settings.getMysqlUsername());
        config.setPassword(settings.getMysqlPassword());
        config.setMaximumPoolSize(settings.getMysqlPoolSize());
        config.setMinimumIdle(settings.getMysqlMinIdle());
        config.setConnectionTimeout(settings.getMysqlConnectionTimeout());
        config.setIdleTimeout(settings.getMysqlIdleTimeout());
        config.setMaxLifetime(settings.getMysqlMaxLifetime());
        config.addDataSourceProperty("cachePrepStmts", "true");
        config.addDataSourceProperty("prepStmtCacheSize", "250");
        config.addDataSourceProperty("prepStmtCacheSqlLimit", "2048");
        dataSource = new HikariDataSource(config);
    }

    public Connection getConnection() throws SQLException {
        HikariDataSource current = dataSource;
        if (current == null || current.isClosed()) {
            throw new SQLException("数据源未初始化或已关闭");
        }
        return current.getConnection();
    }

    private PreparedStatement prepare(Connection connection, String sql) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        return statement;
    }

    // ========== Strict queries ==========

    public PlayerData findPlayer(UUID uuid) {
        Objects.requireNonNull(uuid, "uuid");
        String sql = "SELECT " + PLAYER_COLUMNS + " FROM players WHERE uuid = ?";
        try (Connection connection = getConnection();
             PreparedStatement statement = prepare(connection, sql)) {
            statement.setString(1, uuid.toString());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? readPlayer(result) : null;
            }
        } catch (SQLException error) {
            throw failure("按 UUID 查询玩家", error);
        }
    }

    public PlayerData findPlayerByName(String username) {
        if (username == null || username.trim().isEmpty()) return null;
        String sql = "SELECT " + PLAYER_COLUMNS + " FROM players "
                + "WHERE LOWER(username) = LOWER(?) ORDER BY uuid LIMIT 1";
        try (Connection connection = getConnection();
             PreparedStatement statement = prepare(connection, sql)) {
            statement.setString(1, username.trim());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? readPlayer(result) : null;
            }
        } catch (SQLException error) {
            throw failure("按名称查询玩家", error);
        }
    }

    /** 轻量身份存在性检查：不解密字段，供 AuthMe 导入等高频场景替代 findPlayer + findPlayerByName。 */
    public boolean playerIdentityExists(UUID uuid, String username) {
        if (uuid == null && (username == null || username.trim().isEmpty())) return false;
        String sql = "SELECT 1 FROM players WHERE uuid = ? OR LOWER(username) = LOWER(?) LIMIT 1";
        try (Connection connection = getConnection();
             PreparedStatement statement = prepare(connection, sql)) {
            statement.setString(1, uuid == null ? "" : uuid.toString());
            statement.setString(2, username == null ? "" : username.trim());
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        } catch (SQLException error) {
            throw failure("检查玩家身份", error);
        }
    }

    private PlayerData readPlayer(ResultSet result) throws SQLException {
        try {
            UUID uuid = UUID.fromString(result.getString("uuid"));
            FieldEncryptionService encryption = plugin.getEncryptionService();
            String email = encryption.decrypt(uuid, "email", result.getString("email"));
            String qq = encryption.decrypt(uuid, "qq", result.getString("qq"));
            String totp = encryption.decrypt(uuid, "totp_secret", result.getString("totp_secret"));
            return new PlayerData(uuid, result.getString("username"), result.getString("password_hash"),
                    email, qq, totp, result.getLong("last_login"), result.getLong("register_time"),
                    result.getLong("credential_version"), result.getLong("revision"),
                    result.getLong("totp_last_step"));
        } catch (RuntimeException error) {
            throw new StorageException("玩家记录或密文字段无效", error);
        }
    }

    public List<PlayerData> listPlayers(int offset, int limit, String search) {
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.max(1, Math.min(limit, 500));
        String clean = search == null ? "" : search.trim();
        boolean filtered = !clean.isEmpty();
        String sql = "SELECT " + PLAYER_COLUMNS + " FROM players "
                + (filtered ? "WHERE LOWER(username) LIKE LOWER(?) " : "")
                + "ORDER BY LOWER(username), uuid LIMIT ? OFFSET ?";
        List<PlayerData> players = new ArrayList<>();
        try (Connection connection = getConnection();
             PreparedStatement statement = prepare(connection, sql)) {
            int parameter = 1;
            if (filtered) statement.setString(parameter++, "%" + clean + "%");
            statement.setInt(parameter++, safeLimit);
            statement.setInt(parameter, safeOffset);
            statement.setFetchSize(Math.min(safeLimit, 200));
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) players.add(readPlayer(result));
            }
            return players;
        } catch (SQLException error) {
            throw failure("分页查询玩家", error);
        }
    }

    public int countPlayers(String search) {
        String clean = search == null ? "" : search.trim();
        boolean filtered = !clean.isEmpty();
        String sql = "SELECT COUNT(*) FROM players"
                + (filtered ? " WHERE LOWER(username) LIKE LOWER(?)" : "");
        try (Connection connection = getConnection();
             PreparedStatement statement = prepare(connection, sql)) {
            if (filtered) statement.setString(1, "%" + clean + "%");
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new SQLException("COUNT returned no row");
                return result.getInt(1);
            }
        } catch (SQLException error) {
            throw failure("统计玩家", error);
        }
    }

    // ========== Strict inserts and updates ==========

    public boolean insertPlayer(UUID uuid, String username, String bcryptHash) {
        Objects.requireNonNull(uuid, "uuid");
        Objects.requireNonNull(username, "username");
        Objects.requireNonNull(bcryptHash, "bcryptHash");
        long now = System.currentTimeMillis();
        return insertInternal(new PlayerData(uuid, username, bcryptHash, null, null,
                null, now, now), false);
    }

    public boolean insertImportedPlayer(PlayerData player) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(player.getUuid(), "player.uuid");
        Objects.requireNonNull(player.getUsername(), "player.username");
        Objects.requireNonNull(player.getPasswordHash(), "player.passwordHash");
        if (player.getUsername().trim().isEmpty()) {
            throw new IllegalArgumentException("player.username must not be empty");
        }
        return insertInternal(player, true);
    }

    private boolean insertInternal(PlayerData player, boolean imported) {
        boolean forceNullLookups = false;
        for (int attempt = 0; attempt < 2; attempt++) {
            try (Connection connection = getConnection()) {
                boolean autoCommit = connection.getAutoCommit();
                connection.setAutoCommit(false);
                try {
                    if (identityExists(connection, player.getUuid(), player.getUsername())) {
                        connection.rollback();
                        return false;
                    }
                    FieldEncryptionService encryption = plugin.getEncryptionService();
                    UUID uuid = player.getUuid();
                    String email = imported ? encryption.encrypt(uuid, "email",
                            FieldEncryptionService.normalizeEmail(player.getEmail())) : null;
                    String qq = imported ? encryption.encrypt(uuid, "qq",
                            FieldEncryptionService.normalizeQQ(player.getQq())) : null;
                    String totp = imported ? encryption.encrypt(uuid, "totp_secret",
                            normalizePlainTotp(player.getTotpSecret())) : null;
                    String emailLookup = null;
                    String qqLookup = null;
                    if (imported && !forceNullLookups) {
                        String normalizedEmail = FieldEncryptionService.normalizeEmail(
                                encryption.decrypt(uuid, "email", email));
                        String normalizedQq = FieldEncryptionService.normalizeQQ(
                                encryption.decrypt(uuid, "qq", qq));
                        emailLookup = normalizedEmail == null ? null : encryption.blindIndex("email", normalizedEmail);
                        qqLookup = normalizedQq == null ? null : encryption.blindIndex("qq", normalizedQq);
                        if (bindingConflict(connection, null, true, normalizedEmail, emailLookup)) {
                            emailLookup = null;
                            plugin.getLogger().warning("导入时检测到邮箱绑定冲突，账号仍导入且 email_lookup 置空: " + uuid);
                        }
                        if (bindingConflict(connection, null, false, normalizedQq, qqLookup)) {
                            qqLookup = null;
                            plugin.getLogger().warning("导入时检测到 QQ 绑定冲突，账号仍导入且 qq_lookup 置空: " + uuid);
                        }
                    }

                    String sql = "INSERT INTO players (uuid, username, password_hash, email, qq, "
                            + "totp_secret, last_login, register_time, credential_version, revision, "
                            + "totp_last_step, email_lookup, qq_lookup) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
                    try (PreparedStatement statement = prepare(connection, sql)) {
                        statement.setString(1, uuid.toString());
                        statement.setString(2, player.getUsername());
                        statement.setString(3, player.getPasswordHash());
                        statement.setString(4, email);
                        statement.setString(5, qq);
                        statement.setString(6, totp);
                        statement.setLong(7, player.getLastLogin());
                        statement.setLong(8, player.getRegisterTime());
                        statement.setLong(9, player.getCredentialVersion());
                        statement.setLong(10, player.getRevision());
                        statement.setLong(11, player.getTotpLastStep());
                        statement.setString(12, emailLookup);
                        statement.setString(13, qqLookup);
                        statement.executeUpdate();
                    }
                    connection.commit();
                    return true;
                } catch (SQLException error) {
                    rollback(connection, error);
                    if (isConstraintViolation(error)) {
                        if (imported && attempt == 0) {
                            forceNullLookups = true;
                            continue;
                        }
                        return false;
                    }
                    throw failure("插入玩家", error);
                } catch (RuntimeException error) {
                    rollback(connection, error);
                    throw error;
                } finally {
                    connection.setAutoCommit(autoCommit);
                }
            } catch (SQLException error) {
                if (isConstraintViolation(error) && imported && attempt == 0) {
                    forceNullLookups = true;
                    continue;
                }
                if (isConstraintViolation(error)) return false;
                throw failure("插入玩家", error);
            }
        }
        return false;
    }

    private String normalizePlainTotp(String secret) {
        return secret == null ? null : DatabaseMigration.normalizeTotp(secret);
    }

    private boolean identityExists(Connection connection, UUID uuid, String username) throws SQLException {
        String sql = "SELECT 1 FROM players WHERE uuid = ? OR LOWER(username) = LOWER(?) LIMIT 1";
        try (PreparedStatement statement = prepare(connection, sql)) {
            statement.setString(1, uuid.toString());
            statement.setString(2, username);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    private boolean bindingConflict(Connection connection, UUID excluded, boolean email,
                                    String normalized, String lookup) throws SQLException {
        if (normalized == null || lookup == null) return false;
        String lookupColumn = email ? "email_lookup" : "qq_lookup";
        String valueColumn = email ? "email" : "qq";
        String exclusion = excluded == null ? "" : " AND uuid <> ?";
        try (PreparedStatement statement = prepare(connection, "SELECT 1 FROM players WHERE "
                + lookupColumn + " = ?" + exclusion + " LIMIT 1")) {
            statement.setString(1, lookup);
            if (excluded != null) statement.setString(2, excluded.toString());
            try (ResultSet result = statement.executeQuery()) {
                if (result.next()) return true;
            }
        }

        String sql = "SELECT uuid, " + valueColumn + " FROM players WHERE " + lookupColumn
                + " IS NULL AND " + valueColumn + " IS NOT NULL AND " + valueColumn + " <> ''" + exclusion;
        try (PreparedStatement statement = prepare(connection, sql)) {
            if (excluded != null) statement.setString(1, excluded.toString());
            statement.setFetchSize(100);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    UUID owner = UUID.fromString(result.getString("uuid"));
                    String plain = plugin.getEncryptionService().decrypt(owner,
                            email ? "email" : "qq", result.getString(valueColumn));
                    String candidate = email ? FieldEncryptionService.normalizeEmail(plain)
                            : FieldEncryptionService.normalizeQQ(plain);
                    if (normalized.equals(candidate)) return true;
                }
            }
        }
        return false;
    }

    public boolean updatePasswordStrict(UUID uuid, String newHash,
                                        String expectedOldHash, long expectedVersion) {
        return updatePasswordStrict(uuid, newHash, expectedOldHash, expectedVersion, -1L);
    }

    public boolean updatePasswordStrict(UUID uuid, String newHash, String expectedOldHash,
                                        long expectedVersion, long expectedRevision) {
        Objects.requireNonNull(uuid, "uuid");
        Objects.requireNonNull(newHash, "newHash");
        Objects.requireNonNull(expectedOldHash, "expectedOldHash");
        String sql = "UPDATE players SET password_hash = ?, credential_version = credential_version + 1, "
                + "revision = revision + 1 WHERE uuid = ? AND password_hash = ? AND credential_version = ?"
                + (expectedRevision >= 0 ? " AND revision = ?" : "");
        try (Connection connection = getConnection();
             PreparedStatement statement = prepare(connection, sql)) {
            statement.setString(1, newHash);
            statement.setString(2, uuid.toString());
            statement.setString(3, expectedOldHash);
            statement.setLong(4, expectedVersion);
            if (expectedRevision >= 0) statement.setLong(5, expectedRevision);
            return statement.executeUpdate() == 1;
        } catch (SQLException error) {
            throw failure("CAS 更新密码", error);
        }
    }

    public boolean updateEmailStrict(UUID uuid, String email) { return updateBinding(uuid, email, true, -1L); }
    public boolean updateEmailStrict(UUID uuid, String email, long expectedRevision) {
        return updateBinding(uuid, email, true, expectedRevision);
    }

    public boolean updateQQStrict(UUID uuid, String qq) { return updateBinding(uuid, qq, false, -1L); }
    public boolean updateQQStrict(UUID uuid, String qq, long expectedRevision) {
        return updateBinding(uuid, qq, false, expectedRevision);
    }

    private boolean updateBinding(UUID uuid, String value, boolean email, long expectedRevision) {
        Objects.requireNonNull(uuid, "uuid");
        FieldEncryptionService encryption = plugin.getEncryptionService();
        String field = email ? "email" : "qq";
        String column = email ? "email" : "qq";
        String lookupColumn = email ? "email_lookup" : "qq_lookup";
        String normalized = email ? FieldEncryptionService.normalizeEmail(value)
                : FieldEncryptionService.normalizeQQ(value);
        String encrypted = encryption.encrypt(uuid, field, normalized);
        String lookup = normalized == null ? null : encryption.blindIndex(field, normalized);
        String sql = "UPDATE players SET " + column + " = ?, " + lookupColumn
                + " = ?, revision = revision + 1 WHERE uuid = ?"
                + (expectedRevision >= 0 ? " AND revision = ?" : "");
        try (Connection connection = getConnection()) {
            if (bindingConflict(connection, uuid, email, normalized, lookup)) {
                throw new StorageException((email ? "邮箱" : "QQ") + "已被其他账号绑定");
            }
            try (PreparedStatement statement = prepare(connection, sql)) {
                statement.setString(1, encrypted);
                statement.setString(2, lookup);
                statement.setString(3, uuid.toString());
                if (expectedRevision >= 0) statement.setLong(4, expectedRevision);
                return statement.executeUpdate() == 1;
            }
        } catch (SQLException error) {
            if (isConstraintViolation(error)) {
                throw new StorageException((email ? "邮箱" : "QQ") + "已被其他账号绑定", error);
            }
            throw failure("更新" + (email ? "邮箱" : "QQ"), error);
        }
    }

    public boolean updateTotpSecretStrict(UUID uuid, String secret) {
        return updateTotpSecretStrict(uuid, secret, -1L);
    }

    public boolean updateTotpSecretStrict(UUID uuid, String secret, long expectedRevision) {
        Objects.requireNonNull(uuid, "uuid");
        String encrypted = plugin.getEncryptionService().encrypt(uuid, "totp_secret",
                normalizePlainTotp(secret));
        String sql = "UPDATE players SET totp_secret = ?, totp_last_step = -1, "
                + "revision = revision + 1 WHERE uuid = ?"
                + (expectedRevision >= 0 ? " AND revision = ?" : "");
        try (Connection connection = getConnection();
             PreparedStatement statement = prepare(connection, sql)) {
            statement.setString(1, encrypted);
            statement.setString(2, uuid.toString());
            if (expectedRevision >= 0) statement.setLong(3, expectedRevision);
            return statement.executeUpdate() == 1;
        } catch (SQLException error) {
            throw failure("更新 TOTP 密钥", error);
        }
    }

    public boolean updateTotpLastStepStrict(UUID uuid, long expectedRevision, long step) {
        Objects.requireNonNull(uuid, "uuid");
        String sql = "UPDATE players SET totp_last_step = ?, revision = revision + 1 "
                + "WHERE uuid = ? AND revision = ? AND totp_last_step < ?";
        try (Connection connection = getConnection();
             PreparedStatement statement = prepare(connection, sql)) {
            statement.setLong(1, step);
            statement.setString(2, uuid.toString());
            statement.setLong(3, expectedRevision);
            statement.setLong(4, step);
            return statement.executeUpdate() == 1;
        } catch (SQLException error) {
            throw failure("CAS 更新 TOTP 步数", error);
        }
    }

    public boolean deletePlayerStrict(UUID uuid) {
        Objects.requireNonNull(uuid, "uuid");
        return updateByUuid("DELETE FROM players WHERE uuid = ?", uuid, "删除玩家");
    }

    public boolean deletePlayerStrict(UUID uuid, long expectedRevision) {
        Objects.requireNonNull(uuid, "uuid");
        String sql = "DELETE FROM players WHERE uuid = ? AND revision = ?";
        try (Connection connection = getConnection(); PreparedStatement statement = prepare(connection, sql)) {
            statement.setString(1, uuid.toString()); statement.setLong(2, expectedRevision);
            return statement.executeUpdate() == 1;
        } catch (SQLException error) { throw failure("CAS 删除玩家", error); }
    }

    public boolean updateLastLoginStrict(UUID uuid) {
        Objects.requireNonNull(uuid, "uuid");
        String sql = "UPDATE players SET last_login = ? WHERE uuid = ?";
        try (Connection connection = getConnection();
             PreparedStatement statement = prepare(connection, sql)) {
            statement.setLong(1, System.currentTimeMillis());
            statement.setString(2, uuid.toString());
            return statement.executeUpdate() == 1;
        } catch (SQLException error) {
            throw failure("更新登录时间", error);
        }
    }

    private boolean updateByUuid(String sql, UUID uuid, String action) {
        try (Connection connection = getConnection();
             PreparedStatement statement = prepare(connection, sql)) {
            statement.setString(1, uuid.toString());
            return statement.executeUpdate() == 1;
        } catch (SQLException error) {
            throw failure(action, error);
        }
    }

    // ========== Legacy API delegates ==========

    public boolean isPlayerRegistered(UUID uuid) { return findPlayer(uuid) != null; }
    public boolean isPlayerRegisteredByName(String username) { return findPlayerByName(username) != null; }
    public boolean registerPlayer(UUID uuid, String username, String passwordHash) {
        return insertPlayer(uuid, username, passwordHash);
    }
    public boolean updateLastLogin(UUID uuid) { return updateLastLoginStrict(uuid); }

    public boolean updatePassword(UUID uuid, String newPasswordHash) {
        PlayerData current = findPlayer(uuid);
        return current != null && updatePasswordStrict(uuid, newPasswordHash,
                current.getPasswordHash(), current.getCredentialVersion());
    }

    public String getPasswordHash(UUID uuid) {
        PlayerData player = findPlayer(uuid);
        return player == null ? null : player.getPasswordHash();
    }

    public boolean updateEmail(UUID uuid, String email) { return updateEmailStrict(uuid, email); }
    public String getEmail(UUID uuid) {
        PlayerData player = findPlayer(uuid);
        return player == null ? null : player.getEmail();
    }
    public boolean isEmailBound(String email) { return bindingExists("email", email, true); }
    public boolean hasEmail(UUID uuid) {
        String email = getEmail(uuid);
        return email != null && !email.isEmpty();
    }

    public boolean updateQQ(UUID uuid, String qq) { return updateQQStrict(uuid, qq); }
    public String getQQ(UUID uuid) {
        PlayerData player = findPlayer(uuid);
        return player == null ? null : player.getQq();
    }
    public boolean isQQBound(String qq) { return bindingExists("qq", qq, false); }
    public boolean hasQQ(UUID uuid) {
        String qq = getQQ(uuid);
        return qq != null && !qq.isEmpty();
    }

    private boolean bindingExists(String field, String value, boolean email) {
        String normalized = email ? FieldEncryptionService.normalizeEmail(value)
                : FieldEncryptionService.normalizeQQ(value);
        if (normalized == null) return false;
        String lookup = plugin.getEncryptionService().blindIndex(field, normalized);
        try (Connection connection = getConnection()) {
            return bindingConflict(connection, null, email, normalized, lookup);
        } catch (SQLException error) {
            throw failure("查询绑定状态", error);
        }
    }

    public boolean updateTotpSecret(UUID uuid, String secret) { return updateTotpSecretStrict(uuid, secret); }
    public String getTotpSecret(UUID uuid) {
        PlayerData player = findPlayer(uuid);
        return player == null ? null : player.getTotpSecret();
    }

    public boolean deletePlayer(String username) {
        PlayerData player = findPlayerByName(username);
        return player != null && deletePlayerStrict(player.getUuid());
    }
    public boolean deletePlayer(UUID uuid) { return deletePlayerStrict(uuid); }
    public PlayerData getPlayerData(UUID uuid) { return findPlayer(uuid); }

    public Long getLastLogin(UUID uuid) {
        PlayerData player = findPlayer(uuid);
        return player == null ? null : player.getLastLogin();
    }

    public String getPlayerNameByUUID(UUID uuid) {
        PlayerData player = findPlayer(uuid);
        return player == null ? null : player.getUsername();
    }

    public UUID getUUIDByPlayerName(String username) {
        PlayerData player = findPlayerByName(username);
        return player == null ? null : player.getUuid();
    }

    public boolean updateLoginTime(UUID uuid) { return updateLastLoginStrict(uuid); }
    public boolean updateTOTPSecret(UUID uuid, String secret) { return updateTotpSecretStrict(uuid, secret); }
    public int getRegisteredCount() { return countPlayers(""); }

    // ========== Pool lifecycle ==========

    public void close() {
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
            plugin.getLogger().info("数据库连接池已关闭");
        }
    }

    public boolean isHealthy() {
        try (Connection connection = getConnection()) {
            return connection.isValid(2);
        } catch (Exception error) {
            return false;
        }
    }

    public boolean isMySQL() { return "mysql".equalsIgnoreCase(dbType); }

    private static void rollback(Connection connection, Throwable original) {
        try {
            connection.rollback();
        } catch (SQLException rollback) {
            original.addSuppressed(rollback);
        }
    }

    private static boolean isConstraintViolation(SQLException error) {
        String state = error.getSQLState();
        return state != null && state.startsWith("23");
    }

    private static StorageException failure(String action, SQLException error) {
        return new StorageException("数据库操作失败：" + action, error);
    }
}
