package ru.likeit.web;

import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import ru.likeit.data.Store;

@SpringBootTest(properties = "app.telegram.bot-token=")
@AutoConfigureMockMvc
class ItemSearchWebTest {
    private static final Path TEMP_DIR = tempDirectory();

    @Autowired MockMvc mvc;
    @Autowired Store store;
    @Autowired JwtService jwt;

    private long owner;
    private long stranger;
    private Cookie session;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + TEMP_DIR.resolve("like-it.db"));
        registry.add("app.uploads-dir", () -> TEMP_DIR.resolve("uploads").toString());
    }

    @BeforeEach
    void setUp() {
        store.update("DELETE FROM users WHERE username IN ('search-owner', 'search-stranger')");
        owner = store.insert("INSERT INTO users (username, password_hash) VALUES ('search-owner', 'unused')");
        stranger = store.insert("INSERT INTO users (username, password_hash) VALUES ('search-stranger', 'unused')");
        session = new Cookie("token", jwt.sign(owner, "search-owner", 0));
    }

    @Test
    void searchesEveryFieldWithoutReturningOtherUsersCards() throws Exception {
        card(owner, "Габа горная", "", "", "чай");
        card(owner, "Пуэр", "дымный аромат", "Москва", "выдержанный");
        card(stranger, "Чужая Габа", "дымный аромат", "Москва", "чай");

        mvc.perform(get("/api/items").param("q", "Габа")).andExpect(status().isUnauthorized());
        search("Габ", "").andExpect(jsonPath("$.items[*].title", contains("Габа горная")));
        search("дымн", "").andExpect(jsonPath("$.items[*].title", contains("Пуэр")));
        search("Моск", "").andExpect(jsonPath("$.items[*].title", contains("Пуэр")));
        search("держан", "").andExpect(jsonPath("$.items[*].title", contains("Пуэр")));
        search(" \t", "").andExpect(jsonPath("$.items[*].title", contains("Пуэр", "Габа горная")));
    }

    @Test
    void exactTagFilterCombinesWithSearchAndKeepsNewestFirst() throws Exception {
        card(owner, "Габа горная", "", "", "чай");
        card(owner, "Габа жареная", "", "", "чай");
        card(owner, "Габа в кафе", "", "", "место");
        card(owner, "Другой чай", "", "", "чай");

        search("Габа", "чай").andExpect(jsonPath("$.items[*].title", contains("Габа жареная", "Габа горная")));
        search("", "ча").andExpect(jsonPath("$.items").isEmpty());
    }

    @Test
    void requiresAllWordsIgnoringCaseOrderAndExtraWhitespace() throws Exception {
        card(owner, "Габа горная", "Мягкий вкус", "Москва", "чай");
        card(owner, "Габа жареная", "Дымный вкус", "Москва", "чай");
        card(owner, "Улун", "Мягкий вкус", "Москва", "чай");

        search("габа", "").andExpect(jsonPath("$.items[*].title", contains("Габа жареная", "Габа горная")));
        search("МОСК\u00a0  \t МЯГК  ГАБА ЧАЙ", "чай")
                .andExpect(jsonPath("$.items[*].title", contains("Габа горная")));
        search("габа петербург", "").andExpect(jsonPath("$.items").isEmpty());
    }

    @Test
    void treatsYoVariantsAndPunctuationAsExpectedInPlainText() throws Exception {
        card(owner, "Ёлочный сбор 20%", "", "", "чай");
        card(owner, "Ежевичный сбор", "", "", "чай");

        search("елоч", "").andExpect(jsonPath("$.items[*].title", contains("Ёлочный сбор 20%")));
        search("Е\u0308ЛОЧ", "").andExpect(jsonPath("$.items[*].title", contains("Ёлочный сбор 20%")));
        search("%", "").andExpect(jsonPath("$.items[*].title", contains("Ёлочный сбор 20%")));
    }

    @Test
    void searchesOlderCardsBeyondTheFirstPageOfUnfilteredCards() throws Exception {
        store.createItem(owner, "Редкая находка", "", "", "", null, null, 0);
        store.update("""
                WITH RECURSIVE numbers(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM numbers WHERE n < 501)
                INSERT INTO items (user_id, title) SELECT ?, 'Карточка ' || n FROM numbers
                """, owner);

        search("НАХОДКА", "").andExpect(jsonPath("$.items[*].title", contains("Редкая находка")));
    }

    private ResultActions search(String query, String tag) throws Exception {
        return mvc.perform(get("/api/items").cookie(session).param("q", query).param("tag", tag))
                .andExpect(status().isOk());
    }

    private void card(long user, String title, String comment, String place, String tag) {
        long id = store.createItem(user, title, comment, "", place, null, null, user == stranger ? 1 : 0);
        store.attachTag(id, store.tagIdByName(tag));
    }

    private static Path tempDirectory() {
        try {
            return Files.createTempDirectory("like-it-item-search");
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
