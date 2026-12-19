package ru.likeit.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

import ru.likeit.data.Store;

@SpringBootTest(properties = "app.telegram.bot-token=")
@AutoConfigureMockMvc
class WantTriedWebTest {

    private static final Path TEMP_DIR = temporaryDirectory();
    private static final String ATTEMPT = "0123456789abcdef0123456789abcdef";
    private static final String OTHER_ATTEMPT = "1123456789abcdef0123456789abcdef";
    private static final String SOURCE_TITLE = "<img src=x onerror=alert(1)> Чай";
    private static final byte[] JPEG = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, 0x02};

    @Autowired MockMvc mvc;
    @Autowired Store store;
    @Autowired JwtService jwt;
    @Autowired ObjectMapper mapper;

    private long readerId;
    private long authorId;
    private long sourceId;
    private Cookie readerCookie;
    private Cookie authorCookie;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + TEMP_DIR.resolve("want.db"));
        registry.add("app.uploads-dir", () -> TEMP_DIR.resolve("uploads").toString());
    }

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString();
        String reader = "reader-" + suffix;
        String author = "author-" + suffix;
        readerId = addUser(reader);
        authorId = addUser(author);
        readerCookie = new Cookie("token", jwt.sign(readerId, reader, 0));
        authorCookie = new Cookie("token", jwt.sign(authorId, author, 0));
        sourceId = store.createItem(authorId, SOURCE_TITLE, "Чужой комментарий", "https://example.com/product",
                "Чужое место", null, null, 1);
        store.attachTag(sourceId, store.tagIdByName("чужой тег"));
        store.update("INSERT INTO photos (item_id, filename) VALUES (?, ?)", sourceId, "author.jpg");
        want(readerId, sourceId);
    }

    @Test
    void seedOnlyReturnsTitleAndSaveUsesOnlyOwnData() throws Exception {
        JsonNode seed = read(seed(sourceId, ATTEMPT, readerCookie)
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn());
        assertEquals(1, seed.size());
        assertEquals(SOURCE_TITLE, seed.get("title").asText());
        assertTrue(store.isWanted(readerId, sourceId));
        assertEquals(0, readerItems());

        long newId = read(submit(sourceId, ATTEMPT, readerCookie,
                Map.of("title", "Мой чай", "comment", "Мой комментарий", "tags", List.of("мой тег")),
                jpeg()).andExpect(status().isOk()).andReturn()).get("item_id").asLong();

        assertFalse(store.isWanted(readerId, sourceId));
        assertEquals(1, readerItems());
        assertEquals(List.of("мой тег"), store.tagNamesFor(newId));
        mvc.perform(get("/api/items/{id}", newId).cookie(readerCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.item.title").value("Мой чай"))
                .andExpect(jsonPath("$.item.comment").value("Мой комментарий"))
                .andExpect(jsonPath("$.item.link").value(""))
                .andExpect(jsonPath("$.item.place").value(""))
                .andExpect(jsonPath("$.item.is_public").value(false))
                .andExpect(jsonPath("$.item.photos.length()").value(1))
                .andExpect(jsonPath("$.item.original_item_id").value(sourceId));
        assertFalse(store.itemPhotoFilenames(newId).contains("author.jpg"));
        mvc.perform(get("/api/items/{id}", newId)).andExpect(status().isForbidden());
    }

    @Test
    void retryAfterLostResponseDoesNotDuplicateCardOrPhotos() throws Exception {
        Map<String, Object> form = Map.of("title", "Мой чай");
        long newId = read(submit(sourceId, ATTEMPT, readerCookie, form, jpeg())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").value(false))
                .andReturn()).get("item_id").asLong();
        store.update("DELETE FROM items WHERE id = ?", sourceId);

        submit(sourceId, ATTEMPT, readerCookie, form, jpeg())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").value(true))
                .andExpect(jsonPath("$.item_id").value(newId));
        seed(sourceId, ATTEMPT, readerCookie)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.item_id").value(newId))
                .andExpect(jsonPath("$.title").doesNotExist());
        seed(sourceId, ATTEMPT, authorCookie).andExpect(status().isNotFound());
        assertEquals(1, readerItems());
        assertEquals(1, store.photoCount(newId));
    }

    @Test
    void rejectsUnauthorizedOrStaleSourcesOnSeedAndSave() throws Exception {
        Map<String, Object> form = Map.of("title", "Мой чай");
        mvc.perform(get("/api/items/{id}/tried", sourceId).param("attempt", ATTEMPT))
                .andExpect(status().isUnauthorized());
        submit(sourceId, ATTEMPT, null, form).andExpect(status().isUnauthorized());
        seed(sourceId, "../nope", readerCookie).andExpect(status().isBadRequest());
        want(authorId, sourceId);
        seed(sourceId, ATTEMPT, authorCookie).andExpect(status().isBadRequest());
        submit(sourceId, ATTEMPT, authorCookie, form).andExpect(status().isBadRequest());
        seed(Long.MAX_VALUE, ATTEMPT, readerCookie).andExpect(status().isNotFound());
        submit(Long.MAX_VALUE, ATTEMPT, readerCookie, form).andExpect(status().isNotFound());

        seed(sourceId, ATTEMPT, readerCookie).andExpect(status().isOk());
        store.update("UPDATE items SET is_public = 0 WHERE id = ?", sourceId);
        seed(sourceId, ATTEMPT, readerCookie).andExpect(status().isForbidden());
        submit(sourceId, ATTEMPT, readerCookie, form).andExpect(status().isForbidden());
        assertTrue(store.isWanted(readerId, sourceId));

        store.update("UPDATE items SET is_public = 1 WHERE id = ?", sourceId);
        store.update("DELETE FROM wants WHERE user_id = ? AND item_id = ?", readerId, sourceId);
        seed(sourceId, ATTEMPT, readerCookie).andExpect(status().isConflict());
        submit(sourceId, ATTEMPT, readerCookie, form).andExpect(status().isConflict());
        assertEquals(0, readerItems());
    }

    @Test
    void hidesOriginalAsSoonAsItIsNotPublicEvenOnPublicDerivative() throws Exception {
        long newId = read(submit(sourceId, ATTEMPT, readerCookie, Map.of("title", "Мой чай", "is_public", true))
                .andExpect(status().isOk()).andReturn()).get("item_id").asLong();
        mvc.perform(get("/api/items/{id}", newId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.item.original_item_id").value(sourceId));
        store.update("UPDATE items SET is_public = 0 WHERE id = ?", sourceId);
        mvc.perform(get("/api/items/{id}", newId).cookie(readerCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.item.original_item_id").doesNotExist());
        mvc.perform(get("/api/items/{id}", newId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.item.original_item_id").doesNotExist());
        store.update("DELETE FROM items WHERE id = ?", sourceId);
        mvc.perform(get("/api/items/{id}", newId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.item.original_item_id").doesNotExist());
    }

    @Test
    void failureRollsBackCardPhotosAndWantThenSameAttemptCanSucceed() throws Exception {
        Map<String, Object> form = Map.of("title", "Мой чай");
        long before = uploadedFiles();
        submit(sourceId, ATTEMPT, readerCookie, Map.of("title", "Чай", "link", "javascript:alert(1)"))
                .andExpect(status().isBadRequest());
        submit(sourceId, ATTEMPT, readerCookie, form, jpeg(),
                new MockMultipartFile("photos", "bad.jpg", "image/jpeg", new byte[]{1, 2, 3}))
                .andExpect(status().isBadRequest());
        assertEquals(0, readerItems());
        assertTrue(store.isWanted(readerId, sourceId));
        assertEquals(before, uploadedFiles());

        store.update("""
                CREATE TRIGGER reject_tried_want_deletion BEFORE DELETE ON wants
                WHEN OLD.user_id = %d AND OLD.item_id = %d
                BEGIN SELECT RAISE(ABORT, 'test failure after photos'); END
                """.formatted(readerId, sourceId));
        try {
            submit(sourceId, ATTEMPT, readerCookie, form, jpeg()).andExpect(status().isInternalServerError());
            assertEquals(0, readerItems());
            assertTrue(store.isWanted(readerId, sourceId));
            assertEquals(before, uploadedFiles());
        } finally {
            store.update("DROP TRIGGER reject_tried_want_deletion");
        }

        submit(sourceId, ATTEMPT, readerCookie, form, jpeg()).andExpect(status().isOk());
        submit(sourceId, OTHER_ATTEMPT, readerCookie, form).andExpect(status().isConflict());
        assertEquals(1, readerItems());
        assertFalse(store.isWanted(readerId, sourceId));
        assertEquals(before + 1, uploadedFiles());
    }

    private ResultActions seed(long id, String attempt, Cookie cookie) throws Exception {
        return mvc.perform(get("/api/items/{id}/tried", id).param("attempt", attempt).cookie(cookie));
    }

    private ResultActions submit(long id, String attempt, Cookie cookie, Map<String, Object> form,
                                 MockMultipartFile... photos) throws Exception {
        MockMultipartHttpServletRequestBuilder request = multipart("/api/items/{id}/tried", id);
        request.param("attempt", attempt);
        if (cookie != null) request.cookie(cookie);
        request.file(new MockMultipartFile("item", "item.json", "application/json", mapper.writeValueAsBytes(form)));
        for (MockMultipartFile photo : photos) request.file(photo);
        return mvc.perform(request);
    }

    private JsonNode read(MvcResult result) throws IOException {
        return mapper.readTree(result.getResponse().getContentAsByteArray());
    }

    private static MockMultipartFile jpeg() {
        return new MockMultipartFile("photos", "my.jpg", "image/jpeg", JPEG);
    }

    private long addUser(String name) {
        return store.insert("INSERT INTO users (username, password_hash) VALUES (?, ?)", name, "unused");
    }

    private void want(long userId, long itemId) {
        store.update("INSERT INTO wants (user_id, item_id) VALUES (?, ?)", userId, itemId);
    }

    private int readerItems() {
        return store.queryForList("SELECT id FROM items WHERE user_id = ?", List.of(readerId)).size();
    }

    private static long uploadedFiles() throws IOException {
        try (var files = Files.list(TEMP_DIR.resolve("uploads"))) {
            return files.count();
        }
    }

    private static Path temporaryDirectory() {
        try {
            return Files.createTempDirectory("like-it-want");
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
