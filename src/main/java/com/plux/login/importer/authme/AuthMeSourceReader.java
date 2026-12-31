package com.plux.login.importer.authme;

import com.plux.login.PlayerData;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import org.sqlite.SQLiteConfig;

/** Opens an AuthMe source read-only and streams only authentication-related columns. */
final class AuthMeSourceReader implements AutoCloseable {
    interface RowHandler {
        void accept(PlayerData row) throws SQLException;
    }

    private final SourceConfig settings;
    private final Connection connection;
    private final boolean mysql;
    private final String uuidColumn; // "uuid", "real_uuid", 或 null（需回退到离线 UUID）
    private final boolean hasRealName;
    private final boolean hasEmail;
    private final boolean hasRegDate;
    private final boolean hasLastLogin;

    AuthMeSourceReader(SourceConfig settings) throws SQLException {
        this.settings = settings;
        this.mysql = SourceConfig.MYSQL.equals(settings.getType());
        this.connection = mysql ? openMysql(settings) : openSqlite(settings);
        try {
            Set<String> columns = columns(connection, settings.getTable());
            if (!columns.contains("username") || !columns.contains("password")) {
                throw new SQLException("AuthMe source must contain username and password columns");
            }
            // AuthMe 不同版本的 UUID 列名不同：优先 uuid，其次 real_uuid，都没有则回退离线 UUID。
            String detectedUuidColumn = null;
            if (columns.contains("uuid")) detectedUuidColumn = "uuid";
            else if (columns.contains("real_uuid")) detectedUuidColumn = "real_uuid";
            this.uuidColumn = detectedUuidColumn;
            this.hasRealName = columns.contains("realname");
            this.hasEmail = columns.contains("email");
            this.hasRegDate = columns.contains("regdate");
            this.hasLastLogin = columns.contains("lastlogin");
        } catch (SQLException | RuntimeException error) {
            try {
                connection.close();
            } catch (SQLException close) {
                error.addSuppressed(close);
            }
            throw error;
        }
    }

    private static Connection openSqlite(SourceConfig settings) throws SQLException {
        if (settings.getSqlitePath() == null || settings.getSqlitePath().trim().isEmpty()) {
            throw new SQLException("AuthMe SQLite path is empty");
        }
        File file = new File(settings.getSqlitePath()).getAbsoluteFile();
        if (!file.isFile()) throw new SQLException("AuthMe SQLite file does not exist");
        SQLiteConfig sqlite = new SQLiteConfig();
        sqlite.setReadOnly(true);
        return DriverManager.getConnection("jdbc:sqlite:" + file.getPath(), sqlite.toProperties());
    }

    private static Connection openMysql(SourceConfig settings) throws SQLException {
        if (settings.getHost() == null || settings.getHost().trim().isEmpty()
                || settings.getDatabase() == null || settings.getDatabase().trim().isEmpty()) {
            throw new SQLException("AuthMe MySQL host and database are required");
        }
        if (settings.getPort() < 1 || settings.getPort() > 65535) {
            throw new SQLException("AuthMe MySQL port is invalid");
        }
        String url = "jdbc:mysql://" + settings.getHost().trim() + ":" + settings.getPort()
                + "/" + settings.getDatabase().trim()
                + "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=UTC"
                + "&connectTimeout=10000&socketTimeout=60000"
                + "&readOnly=true";
        Properties properties = new Properties();
        properties.setProperty("user", settings.getUsername() == null ? "" : settings.getUsername());
        properties.setProperty("password", settings.getPassword() == null ? "" : settings.getPassword());
        Connection connection = DriverManager.getConnection(url, properties);
        connection.setReadOnly(true);
        return connection;
    }

    private static Set<String> columns(Connection connection, String table) throws SQLException {
        Set<String> columns = new HashSet<>();
        DatabaseMetaData metadata = connection.getMetaData();
        String[] variants = {table, table.toUpperCase(Locale.ROOT), table.toLowerCase(Locale.ROOT)};
        for (String variant : variants) {
            try (ResultSet result = metadata.getColumns(connection.getCatalog(), null, variant, null)) {
                while (result.next()) {
                    columns.add(result.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
                }
            }
            if (!columns.isEmpty()) break;
        }
        return columns;
    }

    void read(RowHandler handler) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT username, password");
        if (uuidColumn != null) sql.append(", ").append(uuidColumn).append(" AS uuid");
        if (hasRealName) sql.append(", realname");
        if (hasEmail) sql.append(", email");
        if (hasRegDate) sql.append(", regdate");
        if (hasLastLogin) sql.append(", lastlogin");
        sql.append(" FROM ").append(settings.getTable()).append(" ORDER BY LOWER(username), username");
        try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            statement.setQueryTimeout(300);
            statement.setFetchSize(mysql ? Integer.MIN_VALUE : 256);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) handler.accept(map(result));
            }
        }
    }

    private PlayerData map(ResultSet result) throws SQLException {
        String sourceUsername = result.getString("username");
        String realName = hasRealName ? result.getString("realname") : null;
        String username = realName == null || realName.trim().isEmpty() ? sourceUsername : realName;
        username = username == null ? null : username.trim();

        // 优先使用 AuthMe 原生 uuid，没有的话回退到离线 UUID，确保导入后玩家身份一致。
        UUID uuid = null;
        if (uuidColumn != null) {
            String rawUuid = result.getString("uuid");
            if (rawUuid != null && !rawUuid.trim().isEmpty()) {
                try {
                    uuid = UUID.fromString(rawUuid.trim());
                } catch (IllegalArgumentException ignored) {
                    // AuthMe 某些版本可能存非 UUID 格式，让它继续 fallback。
                }
            }
        }
        if (uuid == null && username != null && !username.isEmpty()) {
            uuid = UUID.nameUUIDFromBytes(("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8));
        }
        return new PlayerData(uuid, username, result.getString("password"),
                hasEmail ? result.getString("email") : null, null, null,
                hasLastLogin ? result.getLong("lastlogin") : 0L,
                hasRegDate ? result.getLong("regdate") : 0L);
    }

    @Override
    public void close() throws SQLException {
        connection.close();
    }
}
