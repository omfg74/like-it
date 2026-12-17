package ru.likeit.link;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LinkPreviewServiceTest {

    private static final byte[] JPEG = new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x01};

    private final ScriptedHttp net = new ScriptedHttp();
    private LinkPreviewService service;

    @BeforeEach
    void setUp() {
        net.reset();
        net.host("shop.test", "8.8.8.8");
        net.host("cdn.test", "1.1.1.1");
        service = new LinkPreviewService(new SafeHttp(net, net));
    }

    @Test
    void keepsTheUserUrlAndResolvesTheImageAgainstTheFinalPage() {
        net.page("shop.test", 80, "/go", ScriptedHttp.redirect("http://shop.test/item/1"));
        net.page("shop.test", 80, "/item/1", ScriptedHttp.ok("text/html", """
                <html><head>
                <script type="application/ld+json">
                {"@type":"Product","name":"Чай","description":"Зелёный","image":"/tea.jpg"}
                </script>
                </head></html>
                """.getBytes(StandardCharsets.UTF_8)));
        net.page("shop.test", 80, "/tea.jpg", ScriptedHttp.ok("image/jpeg", JPEG));

        LinkPreview preview = service.preview("http://shop.test/go");
        assertTrue(preview.fetched());
        assertEquals("http://shop.test/go", preview.url());
        assertEquals("Чай", preview.title());
        assertEquals("Зелёный", preview.description());
        assertEquals(LinkPreview.ImageStatus.PRESENT, preview.imageStatus());
        assertArrayEquals(JPEG, preview.image());
        assertEquals("/tea.jpg", net.calls.get(2).pathAndQuery());
        assertEquals(ScriptedHttp.ip("8.8.8.8"), net.calls.get(2).address());
        assertFalse(preview.toMap().containsKey("image_url"));
        assertTrue(preview.toMap().get("image") instanceof java.util.Map<?, ?>);
    }

    @Test
    void ordinaryPageCanBePartial() {
        net.page("shop.test", 443, "/note", ScriptedHttp.ok("text/html", """
                <html><head><meta property="og:title" content="Заметка"></head></html>
                """.getBytes(StandardCharsets.UTF_8)));
        LinkPreview preview = service.preview("https://shop.test/note");
        assertTrue(preview.fetched());
        assertEquals("Заметка", preview.title());
        assertEquals("", preview.description());
        assertEquals(LinkPreview.ImageStatus.ABSENT, preview.imageStatus());
        assertFalse(preview.toMap().containsKey("error"));
    }

    @Test
    void fetchFailureIsNotEmptyMetadata() {
        net.failure = new java.io.IOException("down");
        LinkPreview preview = service.preview("https://shop.test/note");
        assertFalse(preview.fetched());
        assertEquals("https://shop.test/note", preview.url());
        assertTrue(preview.error().contains("Не удалось прочитать"));
        assertFalse(preview.toMap().containsKey("title"));
    }

    @Test
    void rejectsBytesThatAreNotAnImage() {
        net.page("shop.test", 80, "/p", ScriptedHttp.ok("text/html", """
                <html><head>
                <meta property="og:title" content="Чай">
                <meta property="og:image" content="http://cdn.test/a.jpg">
                </head></html>
                """.getBytes(StandardCharsets.UTF_8)));
        net.page("cdn.test", 80, "/a.jpg", ScriptedHttp.ok("image/jpeg", "<html>нет</html>".getBytes()));
        LinkPreview preview = service.preview("http://shop.test/p");
        assertTrue(preview.fetched());
        assertEquals("Чай", preview.title());
        assertEquals(LinkPreview.ImageStatus.REJECTED, preview.imageStatus());
        assertTrue(preview.imageError().contains("не похож"));
    }

    @Test
    void blocksPrivateImageHostAndPrivateImageRedirect() {
        net.page("shop.test", 80, "/p", ScriptedHttp.ok("text/html", """
                <html><head>
                <meta property="og:title" content="Чай">
                <meta property="og:image" content="http://hidden.test/a.jpg">
                </head></html>
                """.getBytes(StandardCharsets.UTF_8)));
        net.host("hidden.test", "10.9.8.7");
        LinkPreview hidden = service.preview("http://shop.test/p");
        assertTrue(hidden.fetched());
        assertEquals("Чай", hidden.title());
        assertEquals(LinkPreview.ImageStatus.UNAVAILABLE, hidden.imageStatus());
        assertTrue(net.calls.stream().noneMatch(call -> "hidden.test".equals(call.hostname())));

        net.calls.clear();
        net.pages.clear();
        net.page("shop.test", 80, "/p", ScriptedHttp.ok("text/html", """
                <html><head>
                <meta property="og:title" content="Чай">
                <meta property="og:image" content="http://cdn.test/a.jpg">
                </head></html>
                """.getBytes(StandardCharsets.UTF_8)));
        net.page("cdn.test", 80, "/a.jpg", ScriptedHttp.redirect("http://127.0.0.1/a.jpg"));
        LinkPreview redirected = service.preview("http://shop.test/p");
        assertEquals(LinkPreview.ImageStatus.UNAVAILABLE, redirected.imageStatus());
        assertTrue(redirected.fetched());
        assertTrue(net.calls.stream().noneMatch(call -> "127.0.0.1".equals(call.hostname())));
    }
}
