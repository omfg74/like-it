package ru.likeit.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import ru.likeit.web.ApiException;

class UploadsTest {

    @TempDir
    Path dir;

    @Test
    void savesJpegAndRejectsHtmlWithJpegName() throws Exception {
        Uploads uploads = new Uploads(dir.toString());
        byte[] jpeg = new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x00, 0x01};
        String name = uploads.save(new MockMultipartFile("photos", "tea.jpg", "application/octet-stream", jpeg));
        assertTrue(Files.exists(dir.resolve(name)));

        byte[] html = "<html><script>alert(1)</script></html>".getBytes();
        MockMultipartFile fake = new MockMultipartFile("photos", "note.jpg", "image/jpeg", html);
        ApiException ex = assertThrows(ApiException.class, () -> uploads.save(fake));
        assertEquals(400, ex.getStatus());
        assertEquals(1, Files.list(dir).count());
    }
}
