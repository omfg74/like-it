package ru.likeit.web;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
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
    private static final String LEGACY_KEY = "11111111-1111-4111-8111-111111111111";
    private static final String DATABASE = legacyDatabase();
    private static final byte[] JPEG = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, 1};

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired Store store;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;
    @Autowired Uploads uploads;

    private long owner;
    private long other;
    private Cookie ownerCookie;
    private Cookie adminCookie;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> DATABASE);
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
    void upgradesOldSqliteSchemaWithoutChangingExistingCollections() throws Exception {
        mvc.perform(get(sharedPath(LEGACY_KEY))).andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Старая подборка"))
                .andExpect(jsonPath("$.entries[0].caption").value("Сохранённая подпись"));
        Cookie legacy = cookie(2, "legacy-collector");
        mvc.perform(get(API + "/1").cookie(legacy)).andExpect(status().isOk())
                .andExpect(jsonPath("$.collection.key").value(LEGACY_KEY));
        mvc.perform(get(API + "/1/collaboration").cookie(legacy)).andExpect(status().isOk())
                .andExpect(jsonPath("$.members").isEmpty())
                .andExpect(jsonPath("$.invitationExpiresAt").isEmpty());
        mvc.perform(put(API + "/1").cookie(legacy).contentType(MediaType.APPLICATION_JSON)
                        .content(draft("После обновления", 1)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.key").value(LEGACY_KEY));
        mvc.perform(get(sharedPath(LEGACY_KEY))).andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("После обновления"));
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

    @Test
    void invitationCanBePreviewedButOnlyAnExplicitJoinConsumesIt() throws Exception {
        JsonNode collection = create("Совместная подборка");
        long id = collection.path("id").asLong();
        String old = issueInvite(id);
        String token = issueInvite(id);
        Cookie guest = account("invite-guest");
        assertNotEquals(old, token);
        assertNotEquals(collection.path("key").asText(), token);

        mvc.perform(post(API + "/invitations/accept").contentType(MediaType.APPLICATION_JSON)
                        .content(tokenBody(token))).andExpect(status().isUnauthorized());
        accept(old, adminCookie, 404);
        accept(collection.path("key").asText(), adminCookie, 404);
        accept(token + "/x", adminCookie, 400);
        accept(token, ownerCookie, 409);
        mvc.perform(post(API + "/invitations/preview").cookie(adminCookie).contentType(MediaType.APPLICATION_JSON)
                        .content(tokenBody(token))).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.title").value("Совместная подборка"))
                .andExpect(jsonPath("$.joinedCollectionId").isEmpty());
        mvc.perform(get(API + "/participating").cookie(adminCookie)).andExpect(jsonPath("$").isEmpty());
        accept(token, adminCookie, 200);
        accept(token, adminCookie, 200); // Повтор после потери успешного ответа
        accept(token, guest, 404);
        mvc.perform(get(API + "/participating").cookie(adminCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(id))
                .andExpect(jsonPath("$.length()").value(1));
        mvc.perform(get(API).cookie(adminCookie)).andExpect(jsonPath("$").isEmpty());

        String next = issueInvite(id);
        accept(next, adminCookie, 409); // Действующий участник не тратит новое приглашение
        mvc.perform(delete(API + "/" + id + "/invitation").cookie(adminCookie))
                .andExpect(status().isNotFound());
        mvc.perform(delete(API + "/" + id + "/invitation").cookie(ownerCookie))
                .andExpect(status().isNoContent());
        mvc.perform(delete(API + "/" + id + "/invitation").cookie(ownerCookie))
                .andExpect(status().isNoContent());
        accept(next, guest, 404);
        String expired = issueInvite(id);
        store.update("UPDATE card_collection_invites SET expires_at = 0 WHERE collection_id = ?", id);
        accept(expired, guest, 404);
        mvc.perform(post(API + "/" + id + "/invitation").cookie(guest)).andExpect(status().isNotFound());
    }

    @Test
    void simultaneousAcceptsOnlyAddOneMember() throws Exception {
        long id = create("Одно место").path("id").asLong();
        String token = issueInvite(id);
        Cookie guest = account("concurrent-guest");
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> {
                start.await();
                return acceptStatus(token, adminCookie);
            });
            var second = executor.submit(() -> {
                start.await();
                return acceptStatus(token, guest);
            });
            start.countDown();
            assertEquals(List.of(200, 404),
                    List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)).stream().sorted().toList());
        }
        mvc.perform(get(API + "/" + id + "/collaboration").cookie(ownerCookie))
                .andExpect(jsonPath("$.members.length()").value(1));
    }

    @Test
    void leavingCannotReactivateAnAlreadyAcceptedInvitation() throws Exception {
        long id = create("Одна попытка").path("id").asLong();
        String token = issueInvite(id);
        accept(token, adminCookie, 200);
        mvc.perform(delete(API + "/" + id + "/participation").cookie(adminCookie))
                .andExpect(status().isNoContent());
        accept(token, adminCookie, 404);
        accept(token, account("next-guest"), 404);
        accept(issueInvite(id), adminCookie, 200);
    }

    @Test
    void contributionsRespectMembershipAndLiveVisibilityAndSurviveOwnerEdits() throws Exception {
        long first = card(owner, "Первая владельца", true);
        long second = card(owner, "Вторая владельца", true);
        long guestId = accountId("contribution-guest");
        Cookie guest = cookie(guestId, "contribution-guest");
        long added = card(other, "Дополнение", true);
        long additional = card(guestId, "Ещё дополнение", true);
        long hidden = card(other, "Приватная", false);
        JsonNode collection = create("Старая", first, second);
        long id = collection.path("id").asLong();
        String base = API + "/" + id;
        String key = collection.path("key").asText();
        String shared = sharedPath(key);
        String contribution = base + "/contributions/" + added;

        addContribution(contribution, adminCookie, "рано", 404);
        accept(issueInvite(id), adminCookie, 200);
        accept(issueInvite(id), guest, 200);
        mvc.perform(get(base).cookie(adminCookie)).andExpect(status().isNotFound());
        mvc.perform(put(base).cookie(adminCookie).contentType(MediaType.APPLICATION_JSON)
                        .content(draft("Чужая", added))).andExpect(status().isNotFound());
        mvc.perform(post(base + "/rotate").cookie(adminCookie)).andExpect(status().isNotFound());
        mvc.perform(delete(base).cookie(adminCookie)).andExpect(status().isNotFound());
        mvc.perform(delete(base + "/members/" + guestId).cookie(adminCookie)).andExpect(status().isNotFound());
        mvc.perform(get(base + "/collaboration").cookie(adminCookie)).andExpect(status().isNotFound());
        for (long disallowed : List.of(hidden, first, additional, Long.MAX_VALUE)) {
            addContribution(base + "/contributions/" + disallowed, adminCookie, "нельзя", 400);
        }
        addContribution(contribution, adminCookie, "я".repeat(301), 400);
        addContribution(contribution, adminCookie, " подпись участника ", 204);
        addContribution(base + "/contributions/" + additional, guest, "вторая подпись", 204);
        addContribution(contribution, adminCookie, " подпись участника ", 204);
        mvc.perform(delete(contribution).cookie(guest)).andExpect(status().isNoContent());

        mvc.perform(put(base).cookie(ownerCookie).contentType(MediaType.APPLICATION_JSON)
                        .content(draft("Новая", second, first))).andExpect(status().isOk());
        mvc.perform(get(base).cookie(ownerCookie)).andExpect(jsonPath("$.entries.length()").value(2));
        mvc.perform(get(shared)).andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Новая"))
                .andExpect(jsonPath("$.entries.length()").value(4))
                .andExpect(jsonPath("$.entries[0].itemId").value(second))
                .andExpect(jsonPath("$.entries[1].itemId").value(first))
                .andExpect(jsonPath("$.entries[2].caption").value("подпись участника"))
                .andExpect(jsonPath("$.entries[3].itemId").value(additional));
        mvc.perform(get(base + "/participation").cookie(adminCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$.entries.length()").value(1));

        store.update("UPDATE items SET is_public = 0 WHERE id = ?", added);
        addContribution(contribution, adminCookie, "не заменяем скрытую подпись", 400);
        mvc.perform(get(shared)).andExpect(jsonPath("$.entries.length()").value(3))
                .andExpect(content().string(not(containsString("подпись участника"))));
        store.update("UPDATE items SET is_public = 1 WHERE id = ?", added);
        store.update("UPDATE users SET is_active = 0 WHERE id = ?", guestId);
        mvc.perform(get(shared)).andExpect(jsonPath("$.entries[2].caption").value("подпись участника"))
                .andExpect(content().string(not(containsString("вторая подпись"))));
        String rotated = json(mvc.perform(post(base + "/rotate").cookie(ownerCookie))
                .andExpect(status().isOk()).andReturn()).path("key").asText();
        mvc.perform(get(shared)).andExpect(status().isNotFound())
                .andExpect(content().string(not(containsString("подпись участника"))));
        shared = sharedPath(rotated);
        mvc.perform(get(shared)).andExpect(jsonPath("$.entries[2].caption").value("подпись участника"));
        mvc.perform(get(base + "/participation").cookie(guest)).andExpect(status().isUnauthorized());
        store.update("UPDATE users SET is_active = 1 WHERE id = ?", guestId);
        mvc.perform(delete(base + "/members/" + guestId).cookie(ownerCookie)).andExpect(status().isNoContent());
        mvc.perform(get(base + "/participation").cookie(guest)).andExpect(status().isNotFound());
        mvc.perform(delete(base + "/participation").cookie(adminCookie)).andExpect(status().isNoContent());
        mvc.perform(delete(base + "/participation").cookie(adminCookie)).andExpect(status().isNoContent());
        mvc.perform(get(shared)).andExpect(jsonPath("$.entries.length()").value(2));
        assertNotNull(store.itemById(added));
        assertNotNull(store.itemById(additional));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM card_collection_contributions WHERE collection_id = ?",
                Integer.class, id));
        accept(issueInvite(id), guest, 200);
        mvc.perform(get(base + "/participation").cookie(guest)).andExpect(jsonPath("$.entries").isEmpty());
    }

    private long accountId(String name) {
        store.update("DELETE FROM users WHERE username = ?", name);
        return store.insert("INSERT INTO users (username, password_hash) VALUES (?, 'unused')", name);
    }

    private Cookie account(String name) {
        return cookie(accountId(name), name);
    }

    private Cookie cookie(long id, String name) {
        return new Cookie("token", jwt.sign(id, name, 0));
    }

    private String issueInvite(long id) throws Exception {
        return json(mvc.perform(post(API + "/" + id + "/invitation").cookie(ownerCookie))
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andReturn()).path("token").asText();
    }

    private void accept(String token, Cookie actor, int statusCode) throws Exception {
        assertEquals(statusCode, acceptStatus(token, actor));
    }

    private int acceptStatus(String token, Cookie actor) throws Exception {
        return mvc.perform(post(API + "/invitations/accept").cookie(actor).contentType(MediaType.APPLICATION_JSON)
                        .content(tokenBody(token))).andReturn().getResponse().getStatus();
    }

    private String tokenBody(String token) throws IOException {
        return mapper.writeValueAsString(Map.of("token", token));
    }

    private void addContribution(String path, Cookie actor, String caption, int statusCode) throws Exception {
        mvc.perform(put(path).cookie(actor).contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("caption", caption))))
                .andExpect(status().is(statusCode));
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

    private static String legacyDatabase() {
        String url = "jdbc:sqlite:" + TEMP_DIR.resolve("like-it.db");
        var source = new DriverManagerDataSource(url);
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
        var old = new JdbcTemplate(source);
        old.execute("""
                CREATE TABLE card_collections (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, owner_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                    share_key TEXT NOT NULL UNIQUE, title TEXT NOT NULL
                )
                """);
        old.execute("""
                CREATE TABLE card_collection_entries (
                    collection_id INTEGER NOT NULL REFERENCES card_collections(id) ON DELETE CASCADE,
                    item_id INTEGER NOT NULL REFERENCES items(id) ON DELETE CASCADE,
                    position INTEGER NOT NULL, caption TEXT NOT NULL,
                    PRIMARY KEY (collection_id, item_id), UNIQUE (collection_id, position)
                )
                """);
        old.update("""
                INSERT INTO users (username, password_hash, role)
                VALUES ('admin', 'unused', 'admin'), ('legacy-collector', 'unused', 'user')
                """);
        old.update("INSERT INTO items (user_id, title, is_public) VALUES (2, 'Старая карточка', 1)");
        old.update("INSERT INTO card_collections (owner_id, share_key, title) VALUES (2, ?, 'Старая подборка')", LEGACY_KEY);
        old.update("INSERT INTO card_collection_entries VALUES (1, 1, 0, 'Сохранённая подпись')");
        return url;
    }

    private static Path tempDirectory() {
        try {
            return Files.createTempDirectory("like-it-collection-test");
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
