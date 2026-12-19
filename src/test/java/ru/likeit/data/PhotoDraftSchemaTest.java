package ru.likeit.data;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class PhotoDraftSchemaTest {
    @Test
    void upgradesExistingPhotoDraftsWithoutLosingTheirTitleOrReplayKey(@TempDir Path temp) {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("like-it.db"));
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("""
                CREATE TABLE photo_drafts (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, user_id INTEGER NOT NULL REFERENCES users(id),
                    chat_id INTEGER NOT NULL, telegram_id INTEGER NOT NULL, update_id INTEGER NOT NULL UNIQUE,
                    message_id INTEGER NOT NULL, filename TEXT NOT NULL, title TEXT NOT NULL DEFAULT '',
                    awaiting_title INTEGER NOT NULL DEFAULT 0, title_update_id INTEGER, status TEXT NOT NULL,
                    item_id INTEGER, created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL
                )
                """);
        var schema = new ResourceDatabasePopulator(new ClassPathResource("schema.sql"));
        schema.execute(source);
        jdbc.update("INSERT INTO users (id, username, password_hash) VALUES (1, 'ada', 'unused')");
        jdbc.update("""
                INSERT INTO photo_drafts (user_id, chat_id, telegram_id, update_id, message_id, filename, title,
                                          title_update_id, status, created_at, expires_at)
                VALUES (1, 501, 501, 10, 11, 'legacy.jpg', 'Габа', 10, 'open', 1700000000000, 1700086400000)
                """);

        var store = new Store(jdbc);
        store.init();
        store.init();

        var draft = store.photoDraftByUpdate(10);
        assertEquals("Габа", draft.title());
        assertEquals("legacy.jpg", draft.filename());
        assertEquals(10, draft.titleVersion());
        assertEquals("", draft.comment());
    }
}
