package ru.likeit.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class HttpLinksTest {

    @Test
    void keepsHttpAndHttps() {
        assertEquals("https://example.com/a", HttpLinks.require(" https://example.com/a "));
        assertEquals("http://192.168.1.137:3000/x", HttpLinks.publicUrl("http://192.168.1.137:3000/x"));
        assertEquals("https://пример.рф/путь", HttpLinks.publicUrl("https://пример.рф/путь"));
        assertEquals("", HttpLinks.require(""));
    }

    @Test
    void rejectsJavascriptAndProtocolRelative() {
        ApiException ex = assertThrows(ApiException.class, () -> HttpLinks.require("javascript:alert(1)"));
        assertEquals(400, ex.getStatus());
        assertEquals("", HttpLinks.publicUrl("javascript:alert(document.cookie)"));
        assertEquals("", HttpLinks.publicUrl("JavaScript:alert(1)"));
        assertEquals("", HttpLinks.publicUrl("//evil.example/a"));
        assertEquals("", HttpLinks.publicUrl("https://example.com/a b"));
    }
}
