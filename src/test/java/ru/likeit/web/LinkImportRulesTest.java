package ru.likeit.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

class LinkImportRulesTest {

    @Test
    void editorRules() throws Exception {
        Process process = new ProcessBuilder("node", "src/test/js/link-import.test.js")
                .redirectErrorStream(true)
                .start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = process.waitFor();
        assertEquals(0, code, output);
        assertTrue(output.contains("link-import rules ok"));
    }
}
