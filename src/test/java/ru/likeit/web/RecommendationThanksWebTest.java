package ru.likeit.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import ru.likeit.data.Store;

@SpringBootTest(properties = {"app.telegram.bot-token=", "spring.datasource.hikari.maximum-pool-size=4"})
@AutoConfigureMockMvc
class RecommendationThanksWebTest {

    private static final Path TEMP_DIR = temporaryDirectory();
    private static final String PASSWORD = "test-password";
    private static final String NO_DETAILS = "$..recommendation_thanked";
    private static final String NO_COUNT = "$..recommendation_thanks_count";
    private static final String SEND = "{\"thanked\":true}";
    private static final String REVOKE = "{\"thanked\":false}";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired Store store;
    @Autowired PasswordHasher hasher;

    private User author;
    private User reader;
    private long sourceId;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + TEMP_DIR.resolve("thanks.db"));
        registry.add("app.uploads-dir", () -> TEMP_DIR.resolve("uploads").toString());
    }

    @BeforeEach
    void setUp() throws Exception {
        author = login("user");
        reader = login("user");
        sourceId = card(author, true);
    }

    @Test
    void optInOnOwnSavedCopyAndOnlyTheAuthorSeesTheAggregate() throws Exception {
        long ownCopy = tryRecommendation(reader, false);
        assertCount(author, null);
        JsonNode sourceBefore = read(detail(sourceId, author));
        JsonNode publicSourceBefore = read(detail(sourceId, null));
        detail(ownCopy, reader).andExpect(status().isOk())
                .andExpect(jsonPath("$.item.original_item_id").value(sourceId))
                .andExpect(jsonPath("$.item.recommendation_thanked").value(false));
        detail(ownCopy, author).andExpect(status().isForbidden());

        mutation(ownCopy, reader, SEND).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.thanked").value(true));
        detail(ownCopy, reader).andExpect(jsonPath("$.item.recommendation_thanked").value(true));
        assertCount(author, 1);
        JsonNode sourceAfter = read(detail(sourceId, author));
        ((ObjectNode) sourceAfter.get("item")).remove("recommendation_thanks_count");
        assertEquals(sourceBefore, sourceAfter);
        assertEquals(publicSourceBefore, read(detail(sourceId, null)));
        detail(ownCopy, author).andExpect(status().isForbidden());
        detail(ownCopy, login("admin")).andExpect(status().isOk())
                .andExpect(jsonPath(NO_DETAILS).doesNotHaveJsonPath())
                .andExpect(jsonPath(NO_COUNT).doesNotHaveJsonPath());
        for (User viewer : List.of(reader, login("admin"))) {
            detail(sourceId, viewer).andExpect(status().isOk())
                    .andExpect(jsonPath(NO_DETAILS).doesNotHaveJsonPath())
                    .andExpect(jsonPath(NO_COUNT).doesNotHaveJsonPath());
        }
        mvc.perform(get("/api/users/{username}", author.username())).andExpect(status().isOk())
                .andExpect(jsonPath(NO_DETAILS).doesNotHaveJsonPath())
                .andExpect(jsonPath(NO_COUNT).doesNotHaveJsonPath());

        long publicCopy = tryRecommendation(reader, true);
        detail(publicCopy, reader).andExpect(jsonPath("$.item.recommendation_thanked").value(true));
        detail(publicCopy, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.item.original_item_id").value(sourceId))
                .andExpect(jsonPath(NO_DETAILS).doesNotHaveJsonPath())
                .andExpect(jsonPath(NO_COUNT).doesNotHaveJsonPath());
        mutation(publicCopy, reader, REVOKE).andExpect(status().isOk())
                .andExpect(jsonPath("$.thanked").value(false));
        mutation(publicCopy, reader, REVOKE).andExpect(status().isOk())
                .andExpect(jsonPath("$.thanked").value(false));
        detail(ownCopy, reader).andExpect(jsonPath("$.item.recommendation_thanked").value(false));
        assertCount(author, null);
    }

    @Test
    void mutationsRequireRealOwnedTrialExplicitBooleanAndAnAvailableOriginal() throws Exception {
        long ownCopy = tryRecommendation(reader, false);
        mutation(ownCopy, null, SEND).andExpect(status().isUnauthorized());
        mutation(ownCopy, author, SEND).andExpect(status().isNotFound());
        mutation(ownCopy, login("admin"), REVOKE).andExpect(status().isNotFound());
        mutation(card(reader, true), reader, SEND).andExpect(status().isNotFound());
        mutation(sourceId, author, SEND).andExpect(status().isNotFound());
        for (String invalid : new String[]{"{}", "{\"thanked\":null}", "{\"thanked\":\"true\"}", "{\"thanked\":1}"}) {
            mutation(ownCopy, reader, invalid).andExpect(status().isBadRequest());
        }
        assertCount(author, null);

        mutation(ownCopy, reader, SEND).andExpect(status().isOk());
        store.update("UPDATE items SET is_public = 0 WHERE id = ?", sourceId);
        detail(ownCopy, reader).andExpect(jsonPath("$.item.recommendation_thanked").value(true))
                .andExpect(jsonPath("$.item.original_item_id").doesNotHaveJsonPath());
        mutation(ownCopy, reader, SEND).andExpect(status().isNotFound());
        assertCount(author, 1);
        mutation(ownCopy, reader, REVOKE).andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false));
        mutation(ownCopy, reader, REVOKE).andExpect(status().isOk());
        detail(ownCopy, reader).andExpect(jsonPath(NO_DETAILS).doesNotHaveJsonPath());
        assertCount(author, null);

        store.update("UPDATE items SET is_public = 1 WHERE id = ?", sourceId);
        mutation(ownCopy, reader, SEND).andExpect(status().isOk());
        store.update("UPDATE users SET is_active = 0 WHERE id = ?", author.id());
        mutation(ownCopy, reader, SEND).andExpect(status().isNotFound());
        // Existing original link and direct reads retain their pre-feature authorization.
        detail(ownCopy, reader).andExpect(jsonPath("$.item.original_item_id").value(sourceId))
                .andExpect(jsonPath("$.item.recommendation_thanked").value(true));
        detail(sourceId, null).andExpect(status().isOk());
        mutation(ownCopy, reader, REVOKE).andExpect(status().isOk());
        detail(ownCopy, reader).andExpect(jsonPath(NO_DETAILS).doesNotHaveJsonPath());

        store.update("UPDATE users SET is_active = 1 WHERE id = ?", author.id());
        detail(ownCopy, reader).andExpect(jsonPath("$.item.recommendation_thanked").value(false));
        assertCount(author, null);
        store.update("UPDATE items SET user_id = ? WHERE id = ?", reader.id(), sourceId);
        checkUnavailable(ownCopy);
    }

    @Test
    void duplicateCopiesAndConcurrentRetriesContributeAtMostOncePerSender() throws Exception {
        long first = tryRecommendation(reader, false);
        long second = tryRecommendation(reader, false);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var ready = new CountDownLatch(2);
            var start = new CountDownLatch(1);
            var results = LongStream.of(first, second).mapToObj(copy -> pool.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Нет старта");
                return mutation(copy, reader, SEND).andExpect(status().isOk())
                        .andExpect(jsonPath("$.thanked").value(true));
            })).toList();
            try {
                assertTrue(ready.await(5, TimeUnit.SECONDS));
            } finally {
                start.countDown();
            }
            for (var result : results) result.get(10, TimeUnit.SECONDS);
        }
        mutation(first, reader, SEND).andExpect(status().isOk());
        assertCount(author, 1);

        User other = login("user");
        mutation(tryRecommendation(other, false), other, SEND).andExpect(status().isOk());
        assertCount(author, 2);
        mutation(second, reader, REVOKE).andExpect(status().isOk());
        assertCount(author, 1);
    }

    @Test
    void deletingTheBackingCopySenderOrOriginalRemovesThanks() throws Exception {
        long backing = tryRecommendation(reader, false);
        long duplicate = tryRecommendation(reader, false);
        mutation(backing, reader, SEND).andExpect(status().isOk());
        mutation(duplicate, reader, SEND).andExpect(status().isOk());
        mvc.perform(delete("/api/items/{id}", backing).cookie(reader.cookie())).andExpect(status().isOk());
        assertCount(author, null);
        detail(duplicate, reader).andExpect(jsonPath("$.item.recommendation_thanked").value(false));
        mutation(duplicate, reader, SEND).andExpect(status().isOk());
        store.update("DELETE FROM users WHERE id = ?", reader.id());
        assertCount(author, null);

        User other = login("user");
        long remainingCopy = tryRecommendation(other, false);
        mutation(remainingCopy, other, SEND).andExpect(status().isOk());
        mvc.perform(delete("/api/items/{id}", sourceId).cookie(author.cookie())).andExpect(status().isOk());
        detail(remainingCopy, other).andExpect(status().isOk())
                .andExpect(jsonPath("$.item.original_item_id").doesNotHaveJsonPath())
                .andExpect(jsonPath(NO_DETAILS).doesNotHaveJsonPath());
        mutation(remainingCopy, other, REVOKE).andExpect(status().isNotFound());
        assertTrue(store.queryForList("SELECT 1 FROM recommendation_thanks WHERE source_item_id = ?",
                List.of(sourceId)).isEmpty());
    }

    private void checkUnavailable(long copy) throws Exception {
        detail(copy, reader).andExpect(status().isOk()).andExpect(jsonPath(NO_DETAILS).doesNotHaveJsonPath());
        mutation(copy, reader, SEND).andExpect(status().isNotFound());
        mutation(copy, reader, REVOKE).andExpect(status().isNotFound());
    }

    private void assertCount(User owner, Integer expected) throws Exception {
        var result = detail(sourceId, owner).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
        var count = jsonPath("$.item.recommendation_thanks_count");
        if (expected == null) result.andExpect(count.doesNotHaveJsonPath());
        else result.andExpect(count.value(expected));
    }

    private long tryRecommendation(User sender, boolean published) throws Exception {
        mvc.perform(post("/api/items/{id}/want", sourceId).cookie(sender.cookie()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.wanted").value(true));
        var result = mvc.perform(multipart("/api/items/{id}/tried", sourceId)
                        .file(new MockMultipartFile("item", "item.json", "application/json", """
                                {"title":"Моя карточка","comment":"Личная заметка","is_public":%s}
                                """.formatted(published).getBytes(StandardCharsets.UTF_8)))
                        .cookie(sender.cookie()).param("attempt", UUID.randomUUID().toString().replace("-", "")))
                .andExpect(status().isOk()).andReturn();
        return mapper.readTree(result.getResponse().getContentAsByteArray()).get("item_id").asLong();
    }

    private ResultActions detail(long id, User viewer) throws Exception {
        var request = get("/api/items/{id}", id);
        if (viewer != null) request.cookie(viewer.cookie());
        return mvc.perform(request);
    }

    private JsonNode read(ResultActions result) throws Exception {
        return mapper.readTree(result.andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }

    private ResultActions mutation(long copy, User sender, String body) throws Exception {
        var request = put("/api/items/{id}/recommendation-thanks", copy).contentType(MediaType.APPLICATION_JSON)
                .content(body);
        if (sender != null) request.cookie(sender.cookie());
        return mvc.perform(request);
    }

    private long card(User user, boolean published) {
        return store.createItem(user.id(), "Рекомендация", "", "", "", null, null, published ? 1 : 0);
    }

    private User login(String role) throws Exception {
        String username = UUID.randomUUID().toString().replace("-", "");
        long id = store.insert("INSERT INTO users (username, password_hash, role) VALUES (?, ?, ?)",
                username, hasher.hash(PASSWORD), role);
        Cookie cookie = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}".formatted(username, PASSWORD)))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("token");
        return new User(id, username, cookie);
    }

    private static Path temporaryDirectory() {
        try {
            return Files.createTempDirectory("like-it-recommendation-thanks");
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private record User(long id, String username, Cookie cookie) {}
}
