package ru.likeit.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import ru.likeit.vision.VisionImages;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "app.vision.api-key=vision-key-do-not-log",
        "app.vision.request-timeout=500ms",
        "app.vision.success-ttl=10m",
        "app.vision.failure-ttl=1s",
        "app.telegram.bot-token=",
        "server.port=0"
})
class VisionRecognitionTest {

    private static final String KEY = "vision-key-do-not-log";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path TEMP_DIR = createTemp();
    private static final HttpServer STUB = startStub();
    private static final HttpServer DECOY = startDecoy();
    private static final int STUB_PORT = STUB.getAddress().getPort();
    private static final String STUB_ORIGIN = "http://127.0.0.1:" + STUB_PORT;
    private static final String STUB_BASE = STUB_ORIGIN + "/v1";
    private static final String DECOY_BASE = "http://127.0.0.1:" + DECOY.getAddress().getPort() + "/v1";

    private enum Mode { LABEL, DOWN, SLEEP, GARBAGE, EMPTY, REDIRECT, REJECT, PAUSE }

    private enum ModelsMode { LIST, EMPTY, GARBAGE, BROKEN, REDIRECT, REJECT }

    private static volatile Mode mode = Mode.LABEL;
    private static volatile ModelsMode modelsMode = ModelsMode.LIST;
    private static volatile int chatHits;
    private static volatile int modelsHits;
    private static volatile int decoyHits;
    private static volatile String lastAuthorization = "";
    private static volatile String lastModelsMethod = "";
    private static volatile String lastModelsAuthorization = "";
    private static volatile String lastDecoyAuthorization = "";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + TEMP_DIR.resolve("like-it.db"));
        registry.add("app.uploads-dir", () -> TEMP_DIR.resolve("uploads").toString());
        registry.add("app.vision.api-origin", () -> STUB_ORIGIN);
    }

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper mapper;

    private ListAppender<ILoggingEvent> logs;
    private Cookie admin;

    @BeforeEach
    void setUp() throws Exception {
        mode = Mode.LABEL;
        modelsMode = ModelsMode.LIST;
        logs = new ListAppender<>();
        logs.start();
        ((Logger) LoggerFactory.getLogger("ru.likeit")).addAppender(logs);
        admin = login("admin", "admin123");
    }

    @AfterEach
    void keyDidNotLeak() {
        for (ILoggingEvent event : logs.list) {
            assertFalse(event.getFormattedMessage().contains(KEY), event.getFormattedMessage());
            if (event.getThrowableProxy() != null && event.getThrowableProxy().getMessage() != null) {
                assertFalse(event.getThrowableProxy().getMessage().contains(KEY));
            }
        }
        ((Logger) LoggerFactory.getLogger("ru.likeit")).detachAppender(logs);
    }

    @AfterAll
    static void stopServers() {
        STUB.stop(0);
        DECOY.stop(0);
    }

    @Test
    void disabledAndUnconfiguredDoNotCallProvider() throws Exception {
        save(false, STUB_BASE, "vision-test");
        JsonNode disabled = visionStatus();
        assertFalse(disabled.path("available").asBoolean());
        assertEquals("Распознавание выключено", disabled.path("reason").asText());
        int hits = chatHits;
        mockMvc.perform(upload(admin)).andExpect(status().isConflict());
        assertEquals(hits, chatHits);

        save(true, "", "");
        JsonNode bare = visionStatus();
        assertFalse(bare.path("available").asBoolean());
        assertEquals("Распознавание не настроено", bare.path("reason").asText());
        mockMvc.perform(upload(admin)).andExpect(status().isConflict());
        assertEquals(hits, chatHits);
    }

    @Test
    void adminCanListModelsWithoutEnablingRecognition() throws Exception {
        save(false, STUB_BASE, "");
        JsonNode settings = json(mockMvc.perform(get("/api/admin/vision").cookie(admin)).andExpect(status().isOk()).andReturn());
        assertTrue(settings.path("key_configured").asBoolean());
        assertTrue(settings.path("key_applies").asBoolean());
        assertFalse(settings.toString().contains(KEY));
        int chats = chatHits;
        JsonNode listed = listModels();
        assertEquals(List.of("qwen2.5vl", "text-only"), mapper.readerForListOf(String.class).readValue(listed.path("models")));
        assertEquals("GET", lastModelsMethod);
        assertEquals("Bearer " + KEY, lastModelsAuthorization);
        assertFalse(listed.toString().contains(KEY));
        assertEquals(chats, chatHits);
        JsonNode status = visionStatus();
        assertFalse(status.path("available").asBoolean());
        assertEquals("Распознавание выключено", status.path("reason").asText());
    }

    @Test
    void modelListNeedsBaseUrlAndRejectsBrokenPayload() throws Exception {
        int hits = modelsHits;
        save(true, "", "");
        mockMvc.perform(post("/api/admin/vision/models").cookie(admin)).andExpect(status().isBadRequest());
        assertEquals(hits, modelsHits);

        save(true, STUB_BASE, "vision-test");
        int chats = chatHits;
        modelsMode = ModelsMode.GARBAGE;
        mockMvc.perform(post("/api/admin/vision/models").cookie(admin)).andExpect(status().isBadGateway());
        modelsMode = ModelsMode.BROKEN;
        mockMvc.perform(post("/api/admin/vision/models").cookie(admin)).andExpect(status().isBadGateway());
        modelsMode = ModelsMode.EMPTY;
        JsonNode empty = listModels();
        assertTrue(empty.path("models").isArray());
        assertEquals(0, empty.path("models").size());
        assertEquals(chats, chatHits);
    }

    @Test
    void modelListDoesNotFollowRedirectOrSendKeyElsewhere() throws Exception {
        save(true, STUB_BASE, "vision-test");
        modelsMode = ModelsMode.REDIRECT;
        int decoys = decoyHits;
        MvcResult redirected = mockMvc.perform(post("/api/admin/vision/models").cookie(admin))
                .andExpect(status().isBadGateway())
                .andReturn();
        assertTrue(redirected.getResponse().getContentAsString(StandardCharsets.UTF_8).contains("перенаправлен"));
        assertEquals(decoys, decoyHits);

        save(true, DECOY_BASE, "");
        JsonNode foreign = json(mockMvc.perform(get("/api/admin/vision").cookie(admin)).andExpect(status().isOk()).andReturn());
        assertFalse(foreign.path("key_applies").asBoolean());
        mockMvc.perform(post("/api/admin/vision/models").cookie(admin)).andExpect(status().isBadGateway());
        assertEquals("", lastDecoyAuthorization);
        assertEquals(decoys + 1, decoyHits);
    }

    @Test
    void modelListDoesNotMakeVisionAvailable() throws Exception {
        mode = Mode.REJECT;
        save(true, STUB_BASE, "vision-test");
        int models = modelsHits;
        JsonNode unavailable = check();
        assertEquals(models, modelsHits);
        assertFalse(unavailable.path("available").asBoolean());
        assertTrue(unavailable.path("reason").asText().contains("код 400"));
    }

    @Test
    void successfulRecognitionDoesNotWriteTheCard() throws Exception {
        save(true, STUB_BASE, "vision-test");
        JsonNode ready = check();
        assertTrue(ready.path("available").asBoolean());
        assertEquals("Bearer " + KEY, lastAuthorization);
        int items = items().size();
        int hits = chatHits;
        JsonNode suggestion = json(mockMvc.perform(upload(admin)).andExpect(status().isOk()).andReturn());
        assertEquals("Чайная Да Хун Пао", suggestion.path("title").asText());
        assertEquals(List.of("чай", "улун"), mapper.readerForListOf(String.class).readValue(suggestion.path("tags")));
        assertTrue(suggestion.path("readable").asBoolean());
        assertEquals(items, items().size());
        JsonNode again = visionStatus();
        assertTrue(again.path("available").asBoolean());
        assertEquals(hits + 1, chatHits);
    }

    @Test
    void cachedStatusIsSharedUntilItExpires() throws Exception {
        save(true, STUB_BASE, "vision-test");
        check();
        int hits = chatHits;
        assertTrue(visionStatus().path("available").asBoolean());
        assertEquals(hits, chatHits);
    }

    @Test
    void unavailableModelRecoversWithoutRestart() throws Exception {
        mode = Mode.DOWN;
        save(true, STUB_BASE, "vision-test");
        JsonNode down = check();
        assertFalse(down.path("available").asBoolean());
        int hits = chatHits;
        assertFalse(visionStatus().path("available").asBoolean());
        assertEquals(hits, chatHits);

        mode = Mode.LABEL;
        Thread.sleep(1200);
        JsonNode back = visionStatus();
        assertTrue(back.path("available").asBoolean());
        assertEquals("", back.path("reason").asText());
    }

    @Test
    void parallelStatusChecksShareOneProbe() throws Exception {
        mode = Mode.PAUSE;
        save(true, STUB_BASE, "vision-test");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        try {
            Future<Integer> first = pool.submit(() -> statusCode(ready, go));
            Future<Integer> second = pool.submit(() -> statusCode(ready, go));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            int hits = chatHits;
            go.countDown();
            assertEquals(200, first.get(5, TimeUnit.SECONDS));
            assertEquals(200, second.get(5, TimeUnit.SECONDS));
            assertEquals(1, chatHits - hits);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void timeoutMarksModelUnavailable() throws Exception {
        mode = Mode.SLEEP;
        save(true, STUB_BASE, "vision-test");
        int decoys = decoyHits;
        JsonNode timedOut = check();
        assertFalse(timedOut.path("available").asBoolean());
        assertEquals("Сервис распознавания не ответил вовремя", timedOut.path("reason").asText());
        assertEquals(decoys, decoyHits);
    }

    @Test
    void invalidResponseIsNotModelOutage() throws Exception {
        mode = Mode.GARBAGE;
        save(true, STUB_BASE, "vision-test");
        assertTrue(check().path("available").asBoolean());
        int hits = chatHits;
        mockMvc.perform(upload(admin)).andExpect(status().isBadGateway());
        JsonNode still = visionStatus();
        assertTrue(still.path("available").asBoolean());
        assertEquals(hits + 1, chatHits);
    }

    @Test
    void unreadableLabelStaysAvailableAndEmpty() throws Exception {
        mode = Mode.EMPTY;
        save(true, STUB_BASE, "vision-test");
        check();
        JsonNode suggestion = json(mockMvc.perform(upload(admin)).andExpect(status().isOk()).andReturn());
        assertFalse(suggestion.path("readable").asBoolean());
        assertEquals("", suggestion.path("title").asText());
        assertTrue(suggestion.path("tags").isEmpty());
        assertTrue(visionStatus().path("available").asBoolean());
    }

    @Test
    void redirectIsNotFollowedAndKeyStaysOffOtherOrigin() throws Exception {
        mode = Mode.REDIRECT;
        save(true, STUB_BASE, "vision-test");
        int decoys = decoyHits;
        JsonNode redirected = check();
        assertFalse(redirected.path("available").asBoolean());
        assertTrue(redirected.path("reason").asText().contains("перенаправлен"));
        assertEquals(decoys, decoyHits);

        save(true, DECOY_BASE, "vision-test");
        int stubHits = chatHits;
        check();
        assertEquals(stubHits, chatHits);
        assertEquals("", lastDecoyAuthorization);
        assertEquals(decoys + 1, decoyHits);
    }

    @Test
    void anonymousIsRejected() throws Exception {
        mockMvc.perform(upload(null)).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/vision/status")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/items/1/photos/1/recognize")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/admin/vision/models")).andExpect(status().isUnauthorized());
    }

    @Test
    void otherUsersSavedPhotoIsForbidden() throws Exception {
        Cookie bob = user("bob-photo");
        long itemId = createItem(bob, "Чужой чай");
        long photoId = uploadPhoto(bob, itemId);
        int hits = chatHits;
        mockMvc.perform(post("/api/items/" + itemId + "/photos/" + photoId + "/recognize").cookie(admin))
                .andExpect(status().isForbidden());
        assertEquals(hits, chatHits);
    }

    @Test
    void ownSavedPhotoIsRecognizedWithoutChangingTheCard() throws Exception {
        save(true, STUB_BASE, "vision-test");
        check();
        Cookie bob = user("bob-own");
        long itemId = createItem(bob, "Старое название");
        long photoId = uploadPhoto(bob, itemId);
        JsonNode before = item(bob, itemId);
        JsonNode suggestion = json(mockMvc.perform(post("/api/items/" + itemId + "/photos/" + photoId + "/recognize")
                .cookie(bob)).andExpect(status().isOk()).andReturn());
        assertEquals("Чайная Да Хун Пао", suggestion.path("title").asText());
        JsonNode after = item(bob, itemId);
        assertEquals(before.path("title").asText(), after.path("title").asText());
        assertEquals(before.path("comment").asText(), after.path("comment").asText());
        assertEquals(before.path("link").asText(), after.path("link").asText());
        assertEquals(before.path("is_public").asBoolean(), after.path("is_public").asBoolean());
        assertEquals(before.path("tags"), after.path("tags"));
    }

    @Test
    void ordinaryUserCannotChangeVisionSettings() throws Exception {
        Cookie bob = user("bob-admin");
        mockMvc.perform(put("/api/admin/vision").cookie(bob)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\":true,\"base_url\":\"" + STUB_BASE + "\",\"model\":\"x\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/admin/vision/check").cookie(bob)).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/admin/vision/models").cookie(bob)).andExpect(status().isForbidden());
        MvcResult settings = mockMvc.perform(get("/api/admin/vision").cookie(admin)).andExpect(status().isOk()).andReturn();
        assertFalse(settings.getResponse().getContentAsString().contains(KEY));
    }

    @Test
    void gifIsRejectedBeforeTheProvider() throws Exception {
        save(true, STUB_BASE, "vision-test");
        check();
        int hits = chatHits;
        byte[] gif = "GIF89a-not-a-photo".getBytes(StandardCharsets.US_ASCII);
        MockMultipartFile file = new MockMultipartFile("photo", "label.gif", "image/gif", gif);
        mockMvc.perform(multipart("/api/items/recognize").file(file).cookie(admin)).andExpect(status().isBadRequest());
        assertEquals(hits, chatHits);
    }

    private int statusCode(CountDownLatch ready, CountDownLatch go) throws Exception {
        ready.countDown();
        assertTrue(go.await(5, TimeUnit.SECONDS));
        return mockMvc.perform(get("/api/vision/status").cookie(admin)).andReturn().getResponse().getStatus();
    }

    private JsonNode listModels() throws Exception {
        return json(mockMvc.perform(post("/api/admin/vision/models").cookie(admin)).andExpect(status().isOk()).andReturn());
    }

    private JsonNode check() throws Exception {
        return json(mockMvc.perform(post("/api/admin/vision/check").cookie(admin)).andExpect(status().isOk()).andReturn());
    }

    private JsonNode visionStatus() throws Exception {
        return json(mockMvc.perform(get("/api/vision/status").cookie(admin)).andExpect(status().isOk()).andReturn());
    }

    private void save(boolean enabled, String baseUrl, String model) throws Exception {
        mockMvc.perform(put("/api/admin/vision").cookie(admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(Map.of("enabled", enabled, "base_url", baseUrl, "model", model))))
                .andExpect(status().isOk());
    }

    private Cookie user(String username) throws Exception {
        mockMvc.perform(post("/api/admin/users").cookie(admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(Map.of(
                        "username", username, "password", "secret1", "display_name", username))))
                .andExpect(status().isOk());
        return login(username, "secret1");
    }

    private long createItem(Cookie cookie, String title) throws Exception {
        JsonNode body = json(mockMvc.perform(post("/api/items").cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(Map.of(
                        "title", title,
                        "comment", "терпкий",
                        "link", "https://example.com/tea",
                        "is_public", true,
                        "tags", List.of("чай")))))
                .andExpect(status().isOk()).andReturn());
        return body.path("item").path("id").asLong();
    }

    private long uploadPhoto(Cookie cookie, long itemId) throws Exception {
        MockMultipartFile file = new MockMultipartFile("photos", "label.png", "image/png", VisionImages.PROBE_PNG);
        JsonNode body = json(mockMvc.perform(multipart("/api/items/" + itemId + "/photos").file(file).cookie(cookie))
                .andExpect(status().isOk()).andReturn());
        return body.path("photos").get(0).path("id").asLong();
    }

    private JsonNode item(Cookie cookie, long id) throws Exception {
        return json(mockMvc.perform(get("/api/items/" + id).cookie(cookie)).andExpect(status().isOk()).andReturn())
                .path("item");
    }

    private JsonNode items() throws Exception {
        return json(mockMvc.perform(get("/api/items").cookie(admin)).andExpect(status().isOk()).andReturn())
                .path("items");
    }

    private MockHttpServletRequestBuilder upload(Cookie cookie) {
        MockMultipartFile file = new MockMultipartFile("photo", "label.png", "image/png", VisionImages.PROBE_PNG);
        MockHttpServletRequestBuilder request = multipart("/api/items/recognize").file(file);
        if (cookie != null) request.cookie(cookie);
        return request;
    }

    private Cookie login(String username, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(Map.of("username", username, "password", password))))
                .andExpect(status().isOk())
                .andReturn();
        String header = result.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        if (header == null || !header.startsWith("token=")) {
            throw new AssertionError("Сервер не выдал cookie входа");
        }
        return new Cookie("token", header.substring("token=".length(), header.indexOf(';')));
    }

    private JsonNode json(MvcResult result) throws Exception {
        return mapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static Path createTemp() {
        try {
            return Files.createTempDirectory("like-it-vision");
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static HttpServer startStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/models", VisionRecognitionTest::models);
            server.createContext("/v1/chat/completions", VisionRecognitionTest::chat);
            server.setExecutor(Executors.newCachedThreadPool());
            server.start();
            return server;
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static HttpServer startDecoy() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                decoyHits++;
                String auth = exchange.getRequestHeaders().getFirst("Authorization");
                lastDecoyAuthorization = auth == null ? "" : auth;
                send(exchange, 200, completion("stolen"));
            });
            server.setExecutor(Executors.newCachedThreadPool());
            server.start();
            return server;
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static void models(HttpExchange exchange) throws IOException {
        modelsHits++;
        lastModelsMethod = exchange.getRequestMethod();
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        lastModelsAuthorization = auth == null ? "" : auth;
        switch (modelsMode) {
            case REDIRECT -> {
                exchange.getResponseHeaders().set("Location", DECOY_BASE + "/steal");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
            }
            case REJECT -> send(exchange, 400, "{\"error\":\"no\"}");
            case GARBAGE -> send(exchange, 200, "не список");
            case BROKEN -> send(exchange, 200, "{\"data\":[{\"id\":1}]}");
            case EMPTY -> send(exchange, 200, "{\"object\":\"list\",\"data\":[]}");
            case LIST -> send(exchange, 200,
                    "{\"object\":\"list\",\"data\":[{\"id\":\"qwen2.5vl\"},{\"id\":\"text-only\"}]}");
        }
    }

    private static void chat(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        chatHits++;
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        lastAuthorization = auth == null ? "" : auth;
        boolean probe = new String(body, StandardCharsets.UTF_8).contains("проверка доступности");
        try {
            switch (mode) {
                case SLEEP -> {
                    Thread.sleep(2000);
                    send(exchange, 200, completion("ok"));
                }
                case PAUSE -> {
                    Thread.sleep(300);
                    send(exchange, 200, completion(probe ? "ok" : labelJson()));
                }
                case REDIRECT -> {
                    exchange.getResponseHeaders().set("Location", DECOY_BASE + "/steal");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                }
                case DOWN -> send(exchange, 503, "{\"error\":\"down\"}");
                case REJECT -> send(exchange, 400, "{\"error\":\"images are not supported\"}");
                case GARBAGE -> send(exchange, 200, completion(probe ? "ok" : "это не json"));
                case EMPTY -> send(exchange, 200, completion(probe ? "ok" : "{\"title\":\"\",\"brand\":\"\",\"tags\":[]}"));
                case LABEL -> send(exchange, 200, completion(probe ? "ok" : labelJson()));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // клиент уже ушёл по таймауту
        }
    }

    private static String labelJson() {
        return "{\"title\":\"Да Хун Пао\",\"brand\":\"Чайная\",\"tags\":[\"чай\",\"улун\"]}";
    }

    private static String completion(String content) throws IOException {
        return JSON.writeValueAsString(Map.of(
                "choices", List.of(Map.of("message", Map.of("content", content)))));
    }

    private static void send(HttpExchange exchange, int code, String body) throws IOException {
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(code, data.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(data);
        }
    }
}
