package ru.likeit.web;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import ru.likeit.data.Store;
import ru.likeit.data.Uploads;

@SpringBootTest(properties = "app.telegram.bot-token=")
@AutoConfigureMockMvc
class CollectionWebTest {
    private static final String API = "/api/collections";
    private static final Path TEMP_DIR = tempDirectory();
    private static final byte[] JPEG = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, 1};

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired Store store;
    @Autowired JwtService jwt;
    @Autowired Uploads uploads;

    private long owner;
    private long other;
    private Cookie ownerCookie;
    private Cookie adminCookie;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + TEMP_DIR.resolve("like-it.db"));
        registry.add("app.uploads-dir", () -> TEMP_DIR.resolve("uploads").toString());
    }

    @BeforeEach
    void setUp() {
        store.update("DELETE FROM users WHERE username = 'collector'");
        other = ((Number) store.userByUsername("admin").get("id")).longValue();
        owner = store.insert("INSERT INTO users (username, password_hash) VALUES ('collector', 'unused')");
        ownerCookie = new Cookie("token", jwt.sign(owner, "collector", 0));
        adminCookie = new Cookie("token", jwt.sign(other, "admin", 0));
    }

    @Test
    void anonymousCanOnlyReadTheExactSharedDetailAndWritesAreOwnerOnly() throws Exception {
        JsonNode collection = create("Чай", card(owner, "Ассам", true));
        long id = collection.path("id").asLong();
        String key = collection.path("key").asText();
        String shared = sharedPath(key);
        mvc.perform(get(shared))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.title").value("Чай"))
                .andExpect(jsonPath("$.entries[0].title").value("Ассам"))
                .andExpect(jsonPath("$.id").doesNotExist())
                .andExpect(jsonPath("$.key").doesNotExist());
        mvc.perform(head(shared)).andExpect(status().isUnauthorized());
        mvc.perform(get(shared + "/extra")).andExpect(status().isUnauthorized());
        mvc.perform(get(API + "/share/" + id)).andExpect(status().isUnauthorized());
        mvc.perform(get(sharedPath(UUID.randomUUID().toString())))
                .andExpect(status().isNotFound())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        mvc.perform(get(API)).andExpect(status().isUnauthorized());
        mvc.perform(get(API + "/cards")).andExpect(status().isUnauthorized());
        mvc.perform(get(API + "/" + id)).andExpect(status().isUnauthorized());
        mvc.perform(post(API).contentType(MediaType.APPLICATION_JSON).content(draft("Чай")))
                .andExpect(status().isUnauthorized());
        mvc.perform(put(API + "/" + id).contentType(MediaType.APPLICATION_JSON).content(draft("Чай")))
                .andExpect(status().isUnauthorized());
        mvc.perform(delete(API + "/" + id)).andExpect(status().isUnauthorized());
        mvc.perform(post(API + "/" + id + "/rotate")).andExpect(status().isUnauthorized());

        mvc.perform(get(API).cookie(adminCookie)).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        mvc.perform(get(API + "/" + id).cookie(adminCookie)).andExpect(status().isNotFound());
        mvc.perform(put(API + "/" + id).cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON).content(draft("Чужая")))
                .andExpect(status().isNotFound());
        mvc.perform(post(API + "/" + id + "/rotate").cookie(adminCookie)).andExpect(status().isNotFound());
        mvc.perform(delete(API + "/" + id).cookie(adminCookie)).andExpect(status().isNotFound());
        mvc.perform(get(shared)).andExpect(status().isOk()).andExpect(jsonPath("$.title").value("Чай"));
    }

    @Test
    void filtersLiveVisibilityDeletionAndOwnershipEvenForStaleMembership() throws Exception {
        long removed = card(owner, "Удаляемая карточка", true);
        long hidden = card(owner, "Скрываемая карточка", true);
        long visible = card(owner, "Остаётся", true);
        long foreign = card(other, "Чужая публичная карточка", true);
        String filename = uploads.saveBytes(JPEG);
        String photo = "/uploads/" + filename;
        store.insert("INSERT INTO photos (item_id, filename) VALUES (?, ?)", hidden, filename);
        JsonNode collection = create("Избранное", removed, hidden, visible);
        long id = collection.path("id").asLong();
        String shared = sharedPath(collection.path("key").asText());
        mvc.perform(get(shared)).andExpect(status().isOk())
                .andExpect(jsonPath("$.entries[1].photoUrl").value(photo));
        mvc.perform(get(photo)).andExpect(status().isOk());

        mvc.perform(put("/api/items/" + hidden).cookie(ownerCookie).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Скрытая карточка\",\"is_public\":false}"))
                .andExpect(status().isOk());
        mvc.perform(delete("/api/items/" + removed).cookie(ownerCookie)).andExpect(status().isOk());
        store.update("""
                INSERT INTO card_collection_entries (collection_id, item_id, position, caption)
                VALUES (?, ?, 3, 'чужая подпись')
                """, id, foreign);

        mvc.perform(get(shared)).andExpect(status().isOk())
                .andExpect(jsonPath("$.entries.length()").value(1))
                .andExpect(jsonPath("$.entries[0].title").value("Остаётся"))
                .andExpect(jsonPath("$.entries[0].caption").value("подпись 2"))
                .andExpect(content().string(not(containsString(filename))));
        mvc.perform(get("/api/items/" + hidden)).andExpect(status().isForbidden());
        mvc.perform(get("/api/items/" + removed)).andExpect(status().isNotFound());
        mvc.perform(get(photo)).andExpect(status().isForbidden());
        mvc.perform(get(API + "/" + id).cookie(ownerCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$.entries.length()").value(2))
                .andExpect(jsonPath("$.entries[0].published").value(false));

        mvc.perform(put(API + "/" + id).cookie(ownerCookie)
                        .contentType(MediaType.APPLICATION_JSON).content(draft("Обновлённая", visible, hidden)))
                .andExpect(status().isOk());
        mvc.perform(get(shared)).andExpect(status().isOk()).andExpect(jsonPath("$.entries.length()").value(1));
        mvc.perform(put("/api/items/" + hidden).cookie(ownerCookie).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Снова публичная\",\"is_public\":true}"))
                .andExpect(status().isOk());
        mvc.perform(get(shared)).andExpect(status().isOk())
                .andExpect(jsonPath("$.entries[1].title").value("Снова публичная"));
        store.update("UPDATE users SET is_active = 0 WHERE id = ?", owner);
        mvc.perform(get(shared)).andExpect(status().isNotFound());
    }

    @Test
    void preservesOrderAndLinkOnEditButInvalidatesOnRotationAndDeletion() throws Exception {
        long first = card(owner, "Первая", true);
        long second = card(owner, "Вторая", true);
        JsonNode collection = create("Старая", first, second);
        long id = collection.path("id").asLong();
        String oldKey = collection.path("key").asText();
        mvc.perform(put(API + "/" + id).cookie(ownerCookie).contentType(MediaType.APPLICATION_JSON)
                        .content(draft("Новая", second, first)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.key").value(oldKey));
        mvc.perform(get(sharedPath(oldKey))).andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Новая"))
                .andExpect(jsonPath("$.entries[0].title").value("Вторая"))
                .andExpect(jsonPath("$.entries[1].title").value("Первая"))
                .andExpect(jsonPath("$.entries[1].caption").value("подпись 1"));
        String key = json(mvc.perform(post(API + "/" + id + "/rotate").cookie(ownerCookie))
                .andExpect(status().isOk()).andReturn()).path("key").asText();
        assertNotEquals(oldKey, key);
        mvc.perform(get(sharedPath(oldKey))).andExpect(status().isNotFound());
        mvc.perform(get(sharedPath(key))).andExpect(status().isOk())
                .andExpect(jsonPath("$.entries[0].title").value("Вторая"));

        mvc.perform(delete(API + "/" + id).cookie(ownerCookie)).andExpect(status().isNoContent());
        mvc.perform(get(sharedPath(key))).andExpect(status().isNotFound());
        mvc.perform(get(API).cookie(ownerCookie)).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        assertNotNull(store.itemById(first));
        assertNotNull(store.itemById(second));
    }

    @Test
    void rejectsNewPrivateForeignMissingAndDuplicateEntriesWithoutPartialChanges() throws Exception {
        long valid = card(owner, "Моя публичная", true);
        long privateId = card(owner, "Моя приватная", false);
        long foreign = card(other, "Чужая", true);
        for (long disallowed : List.of(privateId, foreign, Long.MAX_VALUE)) {
            mvc.perform(post(API).cookie(ownerCookie).contentType(MediaType.APPLICATION_JSON)
                            .content(draft("Недопустимая", valid, disallowed)))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(get(API).cookie(ownerCookie)).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        JsonNode collection = create("Исходная", valid);
        long id = collection.path("id").asLong();
        mvc.perform(put(API + "/" + id).cookie(ownerCookie).contentType(MediaType.APPLICATION_JSON)
                        .content(draft("Не сохранять", privateId)))
                .andExpect(status().isBadRequest());
        mvc.perform(put(API + "/" + id).cookie(ownerCookie).contentType(MediaType.APPLICATION_JSON)
                        .content(draft("Дубликат", valid, valid)))
                .andExpect(status().isBadRequest());
        mvc.perform(get(sharedPath(collection.path("key").asText()))).andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Исходная"))
                .andExpect(jsonPath("$.entries[0].title").value("Моя публичная"));
    }

    @Test
    void pickerSearchesOnlyOwnPublicCardsAndEmptyCollectionRemainsReadable() throws Exception {
        for (int i = 0; i < 26; i++) card(owner, "Чай " + i, true);
        card(owner, "Чай приватный", false);
        card(other, "Чай чужой", true);
        mvc.perform(get(API + "/cards").cookie(ownerCookie).param("q", "чаЙ"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cards.length()").value(25))
                .andExpect(jsonPath("$.hasMore").value(true))
                .andExpect(jsonPath("$.cards[0].title").value("Чай 25"));
        mvc.perform(get(API + "/cards").cookie(ownerCookie).param("q", "25 ЧАЙ"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cards.length()").value(1))
                .andExpect(jsonPath("$.cards[0].title").value("Чай 25"));
        mvc.perform(get(API + "/cards").cookie(ownerCookie).param("q", "ЧАЙ").param("offset", "25"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cards.length()").value(1))
                .andExpect(jsonPath("$.hasMore").value(false))
                .andExpect(jsonPath("$.cards[0].title").value("Чай 0"));
        JsonNode empty = create("Пустая подборка");
        mvc.perform(get(sharedPath(empty.path("key").asText()))).andExpect(status().isOk())
                .andExpect(jsonPath("$.entries").isEmpty());
    }

    private long card(long user, String title, boolean published) {
        return store.createItem(user, title, "", "", "", null, null, published ? 1 : 0);
    }

    private JsonNode create(String title, long... items) throws Exception {
        return json(mvc.perform(post(API).cookie(ownerCookie).contentType(MediaType.APPLICATION_JSON)
                        .content(draft(title, items)))
                .andExpect(status().isCreated()).andReturn());
    }

    private String draft(String title, long... items) throws Exception {
        var entries = new ArrayList<Map<String, Object>>();
        for (long item : items) entries.add(Map.of("itemId", item, "caption", "подпись " + entries.size()));
        return mapper.writeValueAsString(Map.of("title", title, "entries", entries));
    }

    private JsonNode json(MvcResult result) throws IOException {
        return mapper.readTree(result.getResponse().getContentAsByteArray());
    }

    private static String sharedPath(String key) {
        return API + "/share/" + key;
    }

    private static Path tempDirectory() {
        try {
            return Files.createTempDirectory("like-it-collection-test");
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
