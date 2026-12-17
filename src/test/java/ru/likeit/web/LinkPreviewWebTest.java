package ru.likeit.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import ru.likeit.data.Store;
import ru.likeit.link.SafeHttp;
import ru.likeit.link.ScriptedHttp;

@SpringBootTest
@AutoConfigureMockMvc
@Import(LinkPreviewWebTest.FakeNet.class)
@TestPropertySource(properties = {
        "app.telegram.bot-token=",
        "server.port=0"
})
class LinkPreviewWebTest {

    private static final Path TEMP_DIR = createTemp();
    private static final ScriptedHttp NET = new ScriptedHttp();
    private static final byte[] JPEG = new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x02};
    private static final ObjectMapper JSON = new ObjectMapper();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + TEMP_DIR.resolve("like-it.db"));
        registry.add("app.uploads-dir", () -> TEMP_DIR.resolve("uploads").toString());
    }

    @Autowired MockMvc mockMvc;
    @Autowired Store store;
    @Autowired ObjectMapper mapper;

    @BeforeEach
    void setUp() {
        NET.reset();
        NET.host("shop.test", "8.8.8.8");
    }

    @Test
    void previewRequiresLoginAndDoesNotCreateACard() throws Exception {
        mockMvc.perform(post("/api/items/link-preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://shop.test/p\"}"))
                .andExpect(status().isUnauthorized());

        NET.page("shop.test", 443, "/p", ScriptedHttp.ok("text/html", """
                <html><head>
                <meta property="og:title" content="Чай">
                <meta property="og:description" content="Зелёный">
                <meta property="og:image" content="https://shop.test/tea.jpg">
                </head></html>
                """.getBytes(StandardCharsets.UTF_8)));
        NET.page("shop.test", 443, "/tea.jpg", ScriptedHttp.ok("image/jpeg", JPEG));
        MvcResult result = mockMvc.perform(post("/api/items/link-preview")
                        .cookie(login())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("url", "https://shop.test/p"))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body = mapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertTrue(body.get("fetched").asBoolean());
        assertEquals("Чай", body.get("title").asText());
        assertEquals("Зелёный", body.get("description").asText());
        assertEquals("present", body.get("image_status").asText());
        assertEquals("image/jpeg", body.get("image").get("content_type").asText());
        assertEquals(Base64.getEncoder().encodeToString(JPEG), body.get("image").get("base64").asText());
        assertFalse(body.has("image_url"));
        assertEquals(0, store.queryForList("SELECT id FROM items", java.util.List.of()).size());
        assertEquals(0, Files.list(TEMP_DIR.resolve("uploads")).count());
    }

    @Test
    void unavailablePageIsDistinctFromEmptyMetadata() throws Exception {
        NET.page("shop.test", 443, "/empty", ScriptedHttp.ok("text/html",
                "<html><head></head><body>пусто</body></html>".getBytes(StandardCharsets.UTF_8)));
        JsonNode empty = json(mockMvc.perform(post("/api/items/link-preview")
                        .cookie(login())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://shop.test/empty\"}"))
                .andExpect(status().isOk())
                .andReturn());
        assertTrue(empty.get("fetched").asBoolean());
        assertEquals("", empty.get("title").asText());
        assertEquals("absent", empty.get("image_status").asText());
        assertFalse(empty.has("error"));

        NET.failure = new java.io.IOException("down");
        JsonNode failed = json(mockMvc.perform(post("/api/items/link-preview")
                        .cookie(login())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://shop.test/empty\"}"))
                .andExpect(status().isOk())
                .andReturn());
        assertFalse(failed.get("fetched").asBoolean());
        assertTrue(failed.get("error").asText().contains("Не удалось прочитать"));
        assertFalse(failed.has("title"));

        int calls = NET.calls.size();
        JsonNode blocked = json(mockMvc.perform(post("/api/items/link-preview")
                        .cookie(login())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"http://127.0.0.1/secret\"}"))
                .andExpect(status().isOk())
                .andReturn());
        assertFalse(blocked.get("fetched").asBoolean());
        assertTrue(blocked.get("error").asText().contains("не является публичным"));
        assertEquals(calls, NET.calls.size());
    }

    private JsonNode json(MvcResult result) throws Exception {
        return mapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private Cookie login() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("username", "admin", "password", "admin123"))))
                .andExpect(status().isOk())
                .andReturn();
        String header = result.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        if (header == null || !header.startsWith("token=")) throw new AssertionError("нет cookie");
        return new Cookie("token", header.substring("token=".length(), header.indexOf(';')));
    }

    private static Path createTemp() {
        try {
            return Files.createTempDirectory("like-it-preview");
        } catch (java.io.IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @TestConfiguration
    static class FakeNet {
        @Bean
        @Primary
        SafeHttp.Lookup lookup() {
            return NET::resolve;
        }

        @Bean
        @Primary
        SafeHttp.Exchange exchange() {
            return NET::send;
        }
    }
}
