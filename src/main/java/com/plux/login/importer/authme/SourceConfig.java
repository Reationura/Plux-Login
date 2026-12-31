package com.plux.login.importer.authme;

import java.util.Locale;
import java.util.Objects;

/** Immutable AuthMe source settings. The password is used only to open the source connection. */
public final class SourceConfig {
    public static final String SQLITE = "sqlite";
    public static final String MYSQL = "mysql";

    private final String type;
    private final String sqlitePath;
    private final String host;
    private final int port;
    private final String database;
    private final String username;
    private final String password;
    private final String table;

    public SourceConfig(String type, String sqlitePath, String host, int port, String database,
                        String username, String password, String table) {
        this.type = Objects.requireNonNull(type, "type").trim().toLowerCase(Locale.ROOT);
        if (!SQLITE.equals(this.type) && !MYSQL.equals(this.type)) {
            throw new IllegalArgumentException("AuthMe source type must be sqlite or mysql");
        }
        this.sqlitePath = sqlitePath;
        this.host = host;
        this.port = port;
        this.database = database;
        this.username = username;
        this.password = password;
        this.table = table == null || table.trim().isEmpty() ? "authme" : table.trim();
        if (!this.table.matches("[A-Za-z0-9_]+")) {
            throw new IllegalArgumentException("AuthMe table may contain only letters, digits and underscores");
        }
    }

    public static SourceConfig sqlite(String path, String table) {
        return new SourceConfig(SQLITE, path, null, 0, null, null, null, table);
    }

    public static SourceConfig mysql(String host, int port, String database, String username,
                                     String password, String table) {
        return new SourceConfig(MYSQL, null, host, port, database, username, password, table);
    }

    public String getType() { return type; }
    public String getSqlitePath() { return sqlitePath; }
    public String getHost() { return host; }
    public int getPort() { return port; }
    public String getDatabase() { return database; }
    public String getUsername() { return username; }
    public String getPassword() { return password; }
    public String getTable() { return table; }
}
