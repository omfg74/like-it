package ru.likeit.link;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

class PageMetadataTest {

    private static final URI BASE = URI.create("https://shop.test/item/2");

    @Test
    void productBeatsOpenGraphAndOtherSourcesFillGaps() {
        String html = """
                <html><head>
                <script type="application/ld+json">
                {"@type":"Product","name":"Чай","description":"<b>Зелёный</b>"}
                </script>
                <meta property="og:title" content="OG чай">
                <meta property="og:description" content="OG описание">
                <meta property="og:image" content="/pic.jpg">
                <meta name="twitter:title" content="tw">
                <meta name="description" content="meta">
                <title>HTML</title>
                </head><body><h1>Не брать из заголовка</h1></body></html>
                """;
        PageMetadata.Extracted extracted = parse(html);
        assertEquals("Чай", extracted.title());
        assertEquals("Зелёный", extracted.description());
        assertEquals("https://shop.test/pic.jpg", extracted.imageUrl());
        assertEquals("", extracted.imageProblem());
    }

    @Test
    void graphProductAndImageObject() {
        String html = """
                <html><head>
                <script type="application/ld+json">
                {"@graph":[
                  {"@type":"WebSite","name":"Витрина"},
                  {"@type":"Product","name":"Мёд","image":{"@type":"ImageObject","url":"https://cdn.test/m.jpg"}}
                ]}
                </script>
                <meta property="og:title" content="Витрина">
                </head></html>
                """;
        PageMetadata.Extracted extracted = parse(html);
        assertEquals("Мёд", extracted.title());
        assertEquals("https://cdn.test/m.jpg", extracted.imageUrl());
    }

    @Test
    void firstProductDoesNotTakeTheNextProductsImage() {
        String html = """
                <html><head>
                <script type="application/ld+json">
                [{"@type":"Product","name":"Первый"},
                 {"@type":"Product","name":"Второй","image":"https://cdn.test/second.jpg"}]
                </script>
                <meta property="og:image" content="https://cdn.test/og.jpg">
                <meta name="twitter:description" content="Из карточки">
                </head></html>
                """;
        PageMetadata.Extracted extracted = parse(html);
        assertEquals("Первый", extracted.title());
        assertEquals("Из карточки", extracted.description());
        assertEquals("https://cdn.test/og.jpg", extracted.imageUrl());
    }

    @Test
    void ordinaryPageUsesOpenGraphThenTwitterThenHtml() {
        String html = """
                <html><head>
                <meta property="og:title" content="Заметка">
                <meta name="twitter:description" content="Коротко">
                <title>Запасной заголовок</title>
                <meta name="description" content="Из meta">
                <link rel="image_src" href="https://cdn.test/note.jpg">
                </head></html>
                """;
        PageMetadata.Extracted extracted = parse(html);
        assertEquals("Заметка", extracted.title());
        assertEquals("Коротко", extracted.description());
        assertEquals("https://cdn.test/note.jpg", extracted.imageUrl());
    }

    @Test
    void htmlTitleIsLastAndMissingFieldsStayEmpty() {
        String html = """
                <html><head><title>Только название</title>
                <meta name="description" content="Только описание">
                </head><body><p>Этот абзац не описание</p></body></html>
                """;
        PageMetadata.Extracted extracted = parse(html);
        assertEquals("Только название", extracted.title());
        assertEquals("Только описание", extracted.description());
        assertEquals("", extracted.imageUrl());
        assertEquals("", extracted.imageProblem());
    }

    @Test
    void partialTitleDoesNotInventTheRest() {
        PageMetadata.Extracted extracted = parse("""
                <html><head><meta property="og:title" content="Только заголовок"></head></html>
                """);
        assertEquals("Только заголовок", extracted.title());
        assertEquals("", extracted.description());
        assertEquals("", extracted.imageUrl());
    }

    @Test
    void skipsBrokenJsonLdAndRefusesNonHttpImage() {
        String html = """
                <html><head>
                <script type="application/ld+json">{это не json</script>
                <script type="application/ld+json">
                {"@type":["Product","Thing"],"name":"Сыр","image":"javascript:alert(1)"}
                </script>
                </head></html>
                """;
        PageMetadata.Extracted extracted = parse(html);
        assertEquals("Сыр", extracted.title());
        assertEquals("", extracted.imageUrl());
        assertEquals("Адрес фото не является http(s)", extracted.imageProblem());
    }

    @Test
    void emptyPageHasNoFields() {
        PageMetadata.Extracted extracted = parse("<html><head></head><body>привет</body></html>");
        assertEquals("", extracted.title());
        assertEquals("", extracted.description());
        assertTrue(extracted.imageUrl().isEmpty());
    }

    private static PageMetadata.Extracted parse(String html) {
        return PageMetadata.parse(html.getBytes(StandardCharsets.UTF_8), BASE);
    }
}
