package ru.likeit.vision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

class VisionSchemaTest {

    @Test
    void addsVisionTableWithoutTouchingExistingUsers() throws Exception {
        Path db = Files.createTempFile("like-it-old", ".db");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath())) {
            connection.createStatement().execute("CREATE TABLE users (id INTEGER PRIMARY KEY, username TEXT)");
            connection.createStatement().execute("INSERT INTO users (id, username) VALUES (1, 'admin')");
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("schema.sql"));
            connection.createStatement().execute("""
                    INSERT INTO vision_settings (id, enabled, base_url, model)
                    VALUES (1, 0, '', '')
                    ON CONFLICT(id) DO NOTHING
                    """);
            try (ResultSet users = connection.createStatement().executeQuery(
                    "SELECT username FROM users WHERE id = 1")) {
                assertTrue(users.next());
                assertEquals("admin", users.getString(1));
            }
            try (ResultSet settings = connection.createStatement().executeQuery(
                    "SELECT enabled, base_url, model FROM vision_settings WHERE id = 1")) {
                assertTrue(settings.next());
                assertEquals(0, settings.getInt("enabled"));
                assertEquals("", settings.getString("base_url"));
                assertEquals("", settings.getString("model"));
            }
        }
    }
}
