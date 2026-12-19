package ru.likeit.web;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import ru.likeit.data.ItemDuplicateService;
import ru.likeit.data.Store;
import ru.likeit.data.Uploads;
import ru.likeit.vision.LabelSuggestion;
import ru.likeit.vision.VisionImages;
import ru.likeit.vision.VisionService;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"app.telegram.bot-token=", "server.port=0"})
class ItemDuplicateWebTest {

    private static final String LOOKUP_PATH = "/api/items/duplicate-suggestions";
    private static final Path TEMP_DIR = createTempDir();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + TEMP_DIR.resolve("like-it.db"));
        registry.add("app.uploads-dir", () -> TEMP_DIR.resolve("uploads").toString());
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired Store store;
    @Autowired Uploads uploads;
    @Autowired PasswordHasher hasher;
    @MockBean VisionService vision;
    @SpyBean ItemDuplicateService duplicates;

    private Cookie admin;
    private long adminId;
    private long otherUserId;

    @BeforeEach
    void setUp() throws Exception {
        store.update("DELETE FROM items");
        adminId = ((Number) store.userByUsername("admin").get("id")).longValue();
        store.update("DELETE FROM users WHERE username = 'other-duplicate-owner'");
        otherUserId = store.insert("INSERT INTO users (username, password_hash) VALUES (?, ?)",
                "other-duplicate-owner", hasher.hash("not-admin"));

        String header = mvc.perform(jsonPost("/api/auth/login", Map.of(
                        "username", "admin", "password", "admin123")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getHeader(HttpHeaders.SET_COOKIE);
        admin = new Cookie("token", header.substring("token=".length(), header.indexOf(';')));
    }

    @Test
    void requiresLoginAndReturnsOnlyOwnTitlesAndIdsEvenForAdmin() throws Exception {
        long own = item(adminId, "Да, Хун Пао", false);
        item(otherUserId, "Да Хун Пао", false);
        item(otherUserId, "Да Хун Пао", true);
        var body = Map.<String, Object>of("title", "ДА ХУН ПАО", "user_id", otherUserId);

        mvc.perform(jsonPost(LOOKUP_PATH, body)).andExpect(status().isUnauthorized());
        mvc.perform(jsonPost(LOOKUP_PATH, body).cookie(admin))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(content().json("""
                        {"suggestions":[{"id":%d,"title":"Да, Хун Пао"}]}
                        """.formatted(own), true));
    }

    @Test
    void savedPhotoRecognitionKeepsItsResponseAndOptionalLookupExcludesSource() throws Exception {
        long old = item(adminId, "Чай", true);
        long source = item(adminId, "Чай", false);
        String filename = uploads.saveBytes(VisionImages.PROBE_PNG);
        long photoId = store.insert("INSERT INTO photos (item_id, filename) VALUES (?, ?)", source, filename);
        when(vision.recognize(any(byte[].class), eq("image/png")))
                .thenReturn(new LabelSuggestion("ЧАЙ", List.of("зелёный"), true));

        mvc.perform(post("/api/items/{id}/photos/{photoId}/recognize", source, photoId).cookie(admin))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {"title":"ЧАЙ","tags":["зелёный"],"readable":true}
                        """, true));
        mvc.perform(jsonPost(LOOKUP_PATH, Map.of("title", "ЧАЙ", "exclude_id", source)).cookie(admin))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {"suggestions":[{"id":%d,"title":"Чай"}]}
                        """.formatted(old), true));
    }

    @Test
    void lookupFailureDoesNotPreventRecognizingOrSavingTheSameTitle() throws Exception {
        long source = item(adminId, "Чай", false);
        String filename = uploads.saveBytes(VisionImages.PROBE_PNG);
        long photoId = store.insert("INSERT INTO photos (item_id, filename) VALUES (?, ?)", source, filename);
        when(vision.recognize(any(byte[].class), eq("image/png")))
                .thenReturn(new LabelSuggestion("Чай", List.of(), true));
        doThrow(new IllegalStateException("Данные подсказок недоступны"))
                .when(duplicates).suggest(adminId, "Чай", source);

        mvc.perform(post("/api/items/{id}/photos/{photoId}/recognize", source, photoId).cookie(admin))
                .andExpect(status().isOk());
        mvc.perform(jsonPost(LOOKUP_PATH, Map.of("title", "Чай", "exclude_id", source)).cookie(admin))
                .andExpect(status().isInternalServerError());
        mvc.perform(jsonPost("/api/items", Map.of("title", "Чай")).cookie(admin))
                .andExpect(status().isOk());
    }

    @Test
    void acceptsEmptyTitlesAndRejectsAnInvalidExclusion() throws Exception {
        mvc.perform(jsonPost(LOOKUP_PATH, Map.of("title", " \u00A0")).cookie(admin))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"suggestions\":[]}", true));
        mvc.perform(jsonPost(LOOKUP_PATH, Map.of("title", "Чай", "exclude_id", -1)).cookie(admin))
                .andExpect(status().isBadRequest());
        mvc.perform(jsonPost(LOOKUP_PATH, Map.of("title", "Чай", "exclude_id", 1.5)).cookie(admin))
                .andExpect(status().isBadRequest());
    }

    private MockHttpServletRequestBuilder jsonPost(String path, Map<String, Object> body) throws IOException {
        return post(path).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(body));
    }

    private long item(long userId, String title, boolean isPublic) {
        return store.createItem(userId, title, "", "", "", null, null, isPublic ? 1 : 0);
    }

    private static Path createTempDir() {
        try {
            return Files.createTempDirectory("like-it-duplicate-test");
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
