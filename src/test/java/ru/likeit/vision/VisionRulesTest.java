package ru.likeit.vision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import ru.likeit.web.ApiException;

class VisionRulesTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void buildsChatUrlAndKeepsExplicitPort() {
        URI uri = VisionEndpoint.chatCompletions("http://127.0.0.1:11434/v1/");
        assertEquals("http://127.0.0.1:11434/v1/chat/completions", uri.toString());
        assertEquals("http://127.0.0.1:11434", VisionEndpoint.origin(uri));
        assertEquals("http://127.0.0.1:11434/v1/models", VisionEndpoint.models("http://127.0.0.1:11434/v1/").toString());
        assertThrows(ApiException.class, () -> VisionEndpoint.models("  "));
    }

    @Test
    void sendsKeyOnlyToConfiguredOrigin() {
        URI local = URI.create("http://127.0.0.1:11434/v1/chat/completions");
        URI other = URI.create("http://127.0.0.1:9999/v1/chat/completions");
        assertEquals("secret", VisionEndpoint.bearer(" secret ", "http://127.0.0.1:11434", local));
        assertNull(VisionEndpoint.bearer("secret", "http://127.0.0.1:11434", other));
        assertNull(VisionEndpoint.bearer("secret", "", local));
        assertNull(VisionEndpoint.bearer("", "http://127.0.0.1:11434", local));
        URI cloud = URI.create("https://api.openai.com/v1/chat/completions");
        assertEquals("secret", VisionEndpoint.bearer("secret", "https://api.openai.com/v1", cloud));
    }

    @Test
    void rejectsUrlWithPasswordOrWrongScheme() {
        ApiException userInfo = assertThrows(ApiException.class,
                () -> VisionEndpoint.normalizeBaseUrl("https://user:pass@example.com/v1"));
        assertEquals(400, userInfo.getStatus());
        assertThrows(ApiException.class, () -> VisionEndpoint.normalizeBaseUrl("javascript:alert(1)"));
    }

    @Test
    void detectsJpegPngWebpAndRejectsGif() {
        assertEquals("image/jpeg", ImageKind.mediaType(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0}));
        assertEquals("image/png", ImageKind.mediaType(VisionImages.PROBE_PNG));
        byte[] webp = new byte[] {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P'};
        assertEquals("image/webp", ImageKind.mediaType(webp));
        assertNull(ImageKind.mediaType("GIF89a".getBytes()));
        ApiException huge = assertThrows(ApiException.class, () -> ImageKind.checkLength(ImageKind.MAX_BYTES + 1));
        assertEquals(400, huge.getStatus());
        assertThrows(ApiException.class, () -> ImageKind.require("GIF89a-not-a-label".getBytes()));
    }

    @Test
    void foldsBrandIntoTitleAndKeepsUnreadableEmpty() throws Exception {
        LabelSuggestion read = LabelTexts.parse(mapper, completion("""
                {"title":"Да Хун Пао","brand":"Чайная","tags":["Чай","чай","улун"]}
                """));
        assertEquals("Чайная Да Хун Пао", read.title());
        assertEquals(java.util.List.of("чай", "улун"), read.tags());
        assertTrue(read.readable());

        LabelSuggestion already = LabelTexts.parse(mapper, completion("""
                {"title":"Чайная Да Хун Пао","brand":"Чайная","tags":[]}
                """));
        assertEquals("Чайная Да Хун Пао", already.title());

        LabelSuggestion blank = LabelTexts.parse(mapper, completion("""
                {"title":"","brand":"","tags":[]}
                """));
        assertFalse(blank.readable());
        assertEquals("", blank.title());
        assertTrue(blank.tags().isEmpty());
    }

    @Test
    void rejectsUnstructuredCompletion() {
        VisionFailure failure = assertThrows(VisionFailure.class,
                () -> LabelTexts.parse(mapper, completion("на этикетке что-то написано")));
        assertEquals(VisionFailure.Kind.BAD_RESPONSE, failure.kind());
    }

    private static String completion(String content) throws Exception {
        return new ObjectMapper().writeValueAsString(java.util.Map.of(
                "choices", java.util.List.of(java.util.Map.of(
                        "message", java.util.Map.of("content", content.strip())))));
    }
}
