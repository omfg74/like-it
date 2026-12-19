package ru.likeit.data;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class ItemDuplicateServiceTest {

    private SingleConnectionDataSource database;
    private Store store;
    private ItemDuplicateService duplicates;
    private long owner;
    private long other;

    @BeforeEach
    void setUp() {
        database = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(database);
        store = new Store(new JdbcTemplate(database));
        duplicates = new ItemDuplicateService(store);
        owner = store.insert("INSERT INTO users (username, password_hash) VALUES ('owner', 'unused')");
        other = store.insert("INSERT INTO users (username, password_hash) VALUES ('other', 'unused')");
    }

    @AfterEach
    void tearDown() {
        database.destroy();
    }

    @Test
    void matchesCanonicalCyrillicCaseWhitespaceAndCommonPunctuationOnlyForOwner() {
        String title = "Зелёный чай, «Пуэр»!";
        long own = item(owner, title, false);
        item(other, title, false);
        item(other, title, true);
        item(owner, "Зеленый чай Пуэр", true);
        item(owner, "Зелёный чай Пуэр 2024", true);
        item(owner, "Зелёный чай Пуэp", true); // Последняя буква — латинская.

        assertEquals(List.of(new ItemDuplicateService.Suggestion(own, title)),
                duplicates.suggest(owner, "ЗЕЛЕ\u0308НЫЙ\u00A0чай — Пуэр", null));
        assertEquals(List.of(), duplicates.suggest(owner, title, own));
    }

    @Test
    void preservesMeaningfulNumbersAndSymbolsAndSkipsEmptyQueries() {
        item(owner, "C", false);
        item(owner, "C#", false);
        item(owner, "Дозировка 1.5", false);
        item(owner, "Дозировка -15", false);
        item(owner, "…", false);

        assertEquals(List.of(), duplicates.suggest(owner, "C++", null));
        assertEquals(List.of(), duplicates.suggest(owner, "Дозировка 15", null));
        assertEquals(List.of(), duplicates.suggest(owner, "Дозировка 1 5", null));
        assertEquals(List.of(), duplicates.suggest(owner, "\u202F«…» — ", null));
        assertEquals(List.of(), duplicates.suggest(owner, null, null));
    }

    @Test
    void boundsSuggestionsAndOrdersNewestFirstAfterExclusion() {
        List<ItemDuplicateService.Suggestion> own = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            String title = i % 2 == 0 ? "Чай" : "«чай»";
            own.add(new ItemDuplicateService.Suggestion(item(owner, title, i % 2 == 0), title));
        }
        long foreign = item(other, "Чай", true);

        assertEquals(own.reversed().subList(0, 5), duplicates.suggest(owner, "ЧАЙ", foreign));
        assertEquals(own.reversed().subList(1, 6), duplicates.suggest(owner, "ЧАЙ", own.getLast().id()));
    }

    @Test
    void findsOlderMatchesBeyondTheFirstPageOfCandidates() {
        long older = item(owner, "Чай", false);
        for (int i = 0; i < 150; i++) {
            item(owner, "Напиток " + i, false);
        }

        assertEquals(List.of(new ItemDuplicateService.Suggestion(older, "Чай")),
                duplicates.suggest(owner, "чай", null));
    }

    private long item(long userId, String title, boolean isPublic) {
        return store.createItem(userId, title, "", "", "", null, null, isPublic ? 1 : 0);
    }
}
