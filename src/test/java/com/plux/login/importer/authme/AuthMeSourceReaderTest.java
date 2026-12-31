package com.plux.login.importer.authme;

import com.plux.login.PlayerData;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class AuthMeSourceReaderTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void streamsSqliteAndMapsRealNameToOfflineUuid() throws Exception {
        File source = temporary.newFile("authme.db");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + source.getPath())) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE authme (id INTEGER PRIMARY KEY, username VARCHAR(32), "
                        + "realname VARCHAR(32), password VARCHAR(255), email VARCHAR(255), "
                        + "regdate BIGINT, lastlogin BIGINT, x DOUBLE, y DOUBLE, z DOUBLE, "
                        + "world VARCHAR(32), isLogged INTEGER)");
            }
            insert(connection, "alice", "AliceReal", "$SHA$salt$" + repeat('a', 64),
                    "Alice@Example.com", 123L, 456L);
            insert(connection, "Bob", null, "$argon2id$unsupported", null, 222L, 333L);
        }

        List<PlayerData> rows = new ArrayList<>();
        try (AuthMeSourceReader reader = new AuthMeSourceReader(
                SourceConfig.sqlite(source.getPath(), "authme"))) {
            reader.read(rows::add);
        }
        assertEquals(2, rows.size());
        PlayerData first = rows.get(0);
        assertEquals("AliceReal", first.getUsername());
        assertEquals(UUID.nameUUIDFromBytes("OfflinePlayer:AliceReal".getBytes(StandardCharsets.UTF_8)),
                first.getUuid());
        assertEquals("Alice@Example.com", first.getEmail());
        assertEquals(123L, first.getRegisterTime());
        assertEquals(456L, first.getLastLogin());
        assertNull(first.getQq());
        assertNull(first.getTotpSecret());
        assertEquals("Bob", rows.get(1).getUsername());
        assertEquals("$argon2id$unsupported", rows.get(1).getPasswordHash());
        assertEquals("UNKNOWN", AuthMeHashClassifier.classify(rows.get(1).getPasswordHash()));
        assertTrue(AuthMeHashClassifier.isSupported(first.getPasswordHash()));
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsSqlInjectionInTableName() {
        SourceConfig.sqlite("unused.db", "authme;DROP_TABLE");
    }

    private void insert(Connection connection, String username, String realName, String hash,
                        String email, long registered, long login) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("INSERT INTO authme "
                + "(username, realname, password, email, regdate, lastlogin, x, y, z, world, isLogged) "
                + "VALUES (?, ?, ?, ?, ?, ?, 1, 2, 3, 'world', 1)")) {
            statement.setString(1, username);
            statement.setString(2, realName);
            statement.setString(3, hash);
            statement.setString(4, email);
            statement.setLong(5, registered);
            statement.setLong(6, login);
            statement.executeUpdate();
        }
    }

    private String repeat(char value, int count) {
        StringBuilder result = new StringBuilder(count);
        for (int i = 0; i < count; i++) result.append(value);
        return result.toString();
    }
}
