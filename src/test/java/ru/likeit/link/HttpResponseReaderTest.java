package ru.likeit.link;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.Test;

class HttpResponseReaderTest {

    @Test
    void readsChunkedGzipAndStopsAtTheByteLimit() throws Exception {
        byte[] chunked = """
                HTTP/1.1 200 OK\r
                Transfer-Encoding: chunked\r
                \r
                5\r
                hello\r
                0\r
                \r
                """.getBytes(StandardCharsets.US_ASCII);
        SafeHttp.Response hello = HttpResponseReader.read(new ByteArrayInputStream(chunked), 100);
        assertEquals("hello", new String(hello.body(), StandardCharsets.US_ASCII));
        assertTrue(!hello.truncated());

        byte[] raw = "страница".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream gz = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(gz)) {
            gzip.write(raw);
        }
        byte[] packed = gz.toByteArray();
        String head = "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: " + packed.length + "\r\n\r\n";
        ByteArrayOutputStream message = new ByteArrayOutputStream();
        message.write(head.getBytes(StandardCharsets.US_ASCII));
        message.write(packed);
        SafeHttp.Response page = HttpResponseReader.read(new ByteArrayInputStream(message.toByteArray()), 1000);
        assertArrayEquals(raw, page.body());

        byte[] big = ("HTTP/1.1 200 OK\r\nContent-Length: 20\r\n\r\n" + "a".repeat(20))
                .getBytes(StandardCharsets.US_ASCII);
        SafeHttp.Response cut = HttpResponseReader.read(new ByteArrayInputStream(big), 4);
        assertEquals(4, cut.body().length);
        assertTrue(cut.truncated());
    }

    @Test
    void unsupportedCompressionIsAnError() {
        byte[] body = "HTTP/1.1 200 OK\r\nContent-Encoding: deflate\r\nContent-Length: 1\r\n\r\nx"
                .getBytes(StandardCharsets.US_ASCII);
        IOException ex = assertThrows(IOException.class,
                () -> HttpResponseReader.read(new ByteArrayInputStream(body), 100));
        assertTrue(ex.getMessage().contains("Сжатие"));
    }
}
