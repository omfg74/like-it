package ru.likeit.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import ru.likeit.data.Store;

@SpringBootTest(properties = "app.telegram.bot-token=")
@AutoConfigureMockMvc
class ItemRelatedWebTest {
    private static final Path TEMP_DIR = tempDirectory();
    private static final String OLD = "2026-01-01 10:00:00";
    private static final String RECENT = "2026-01-02 10:00:00";
    private static final String LATEST = "2026-01-03 10:00:00";

    @Autowired MockMvc mvc;
    @Autowired Store store;
    @Autowired JwtService jwt;
    @Autowired AuthInterceptor auth;

    private long owner;
    private long other;
    private Cookie ownerCookie;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + TEMP_DIR.resolve("like-it.db"));
        registry.add("app.uploads-dir", () -> TEMP_DIR.resolve("uploads").toString());
    }

    @BeforeEach
    void setUp() {
        String ownerName = "owner-" + UUID.randomUUID();
        owner = user(ownerName);
        other = user("other-" + UUID.randomUUID());
        ownerCookie = new Cookie("token", jwt.sign(owner, ownerName, 0));
    }

    @Test
    void ranksBySharedTagsThenCreationAndIdAndReturnsAtMostFour() throws Exception {
        long source = card(owner, "Исходная", true, LATEST, "чай", "китай", "улун");
        long best = card(owner, "Три совпадения", true, OLD, "чай", "китай", "улун");
        long older = card(owner, "Два совпадения, раньше", true, OLD, "чай", "китай");
        long lowerId = card(owner, "Два совпадения, меньший id", true, RECENT, "чай", "улун");
        long higherId = card(owner, "Два совпадения, больший id", true, RECENT, "китай", "улун", "закуска");
        card(owner, "Одно совпадение, но самая свежая", true, LATEST, "улун");
        card(other, "Чужая карточка", true, LATEST, "чай", "китай", "улун");
        long hidden = card(owner, "Приватная карточка", false, LATEST, "чай", "китай", "улун");
        store.update("UPDATE items SET updated_at = ? WHERE id = ?", LATEST, older);
        store.insert("INSERT INTO photos (item_id, filename) VALUES (?, ?)", best, "public.jpg");
        store.insert("INSERT INTO photos (item_id, filename) VALUES (?, ?)", hidden, "private.jpg");

        mvc.perform(get(path(source)))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(content().json("""
                        {"items":[
                          {"id":%d,"title":"Три совпадения"},
                          {"id":%d,"title":"Два совпадения, больший id"},
                          {"id":%d,"title":"Два совпадения, меньший id"},
                          {"id":%d,"title":"Два совпадения, раньше"}
                        ]}
                        """.formatted(best, higherId, lowerId, older), true));
    }

    @Test
    void emptyResultDoesNotFallBackToUntaggedUnrelatedOrOtherAuthorsCards() throws Exception {
        long source = card(owner, "Источник с тегом", true, OLD, "чай");
        long untagged = card(owner, "Без тегов", true, RECENT);
        card(owner, "Другой тег", true, RECENT, "кофе");
        card(other, "Чужая с общим тегом", true, RECENT, "чай");
        card(owner, "Приватная с общим тегом", false, RECENT, "чай");

        for (long id : List.of(source, untagged)) {
            mvc.perform(get(path(id)))
                    .andExpect(status().isOk())
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                    .andExpect(content().json("{\"items\":[]}", true));
        }
    }

    @Test
    void visibilityChangesTakeEffectAndAnUnavailableSourceNeverReturnsAnyFields() throws Exception {
        long source = card(owner, "Закрываемый источник", true, OLD, "чай");
        long candidate = card(owner, "Скрываемая рекомендация", true, RECENT, "чай");
        store.insert("INSERT INTO photos (item_id, filename) VALUES (?, ?)", source, "source.jpg");
        store.insert("INSERT INTO photos (item_id, filename) VALUES (?, ?)", candidate, "candidate.jpg");

        mvc.perform(get(path(source))).andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(candidate));
        store.update("UPDATE items SET is_public = 0 WHERE id = ?", candidate);
        mvc.perform(get(path(source))).andExpect(status().isOk()).andExpect(content().json("{\"items\":[]}", true));
        store.update("UPDATE items SET is_public = 1 WHERE id = ?", candidate);

        store.update("UPDATE items SET is_public = 0 WHERE id = ?", source);
        assertUnavailable(source);
        assertUnavailable(source, ownerCookie);
        long adminId = ((Number) store.userByUsername("admin").get("id")).longValue();
        assertUnavailable(source, new Cookie("token", jwt.sign(adminId, "admin", 0)));
        assertUnavailable(Long.MAX_VALUE);
        store.update("UPDATE items SET is_public = 1 WHERE id = ?", source);
        store.update("UPDATE users SET is_active = 0 WHERE id = ?", owner);
        assertUnavailable(source);
        assertUnavailable(source, ownerCookie);
    }

    @Test
    void anonymousExceptionIsOnlyForTheExactGetRoute() throws Exception {
        long source = card(owner, "Публичная", true, OLD);
        String path = path(source);

        mvc.perform(get(path)).andExpect(status().isOk());
        mvc.perform(head(path)).andExpect(status().isUnauthorized());
        mvc.perform(get(path + "/")).andExpect(status().isUnauthorized());
        mvc.perform(get(path + "/extra")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/items/no-id/related")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/items/" + source + "/tried")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/items")).andExpect(status().isUnauthorized());

        // Для POST Spring отклоняет несовпадающий метод ещё до вызова interceptor.
        var response = new MockHttpServletResponse();
        assertFalse(auth.preHandle(new MockHttpServletRequest("POST", path), response, new Object()));
        assertEquals(401, response.getStatus());
    }

    private void assertUnavailable(long id, Cookie... cookies) throws Exception {
        var request = get(path(id));
        if (cookies.length > 0) request.cookie(cookies);
        mvc.perform(request)
                .andExpect(status().isNotFound())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(content().json("{\"error\":\"Карточка не найдена\"}", true));
    }

    private long user(String name) {
        return store.insert("INSERT INTO users (username, password_hash) VALUES (?, 'unused')", name);
    }

    private long card(long user, String title, boolean published, String createdAt, String... tags) {
        long id = store.createItem(user, title, "Не входит в выдачу", "https://example.org", "Место",
                null, null, published ? 1 : 0);
        store.update("UPDATE items SET created_at = ?, updated_at = ? WHERE id = ?", createdAt, createdAt, id);
        for (String tag : tags) store.attachTag(id, store.tagIdByName(tag));
        return id;
    }

    private static String path(long id) {
        return "/api/items/" + id + "/related";
    }

    private static Path tempDirectory() {
        try {
            return Files.createTempDirectory("like-it-item-related-test");
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
