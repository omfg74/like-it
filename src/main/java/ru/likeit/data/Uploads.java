package ru.likeit.data;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import ru.likeit.web.ApiException;

/** Файлы фотографий: сохранение и удаление в каталоге uploads. */
@Component
public class Uploads {

    private static final Set<String> ALLOWED_EXT = Set.of(".jpg", ".jpeg", ".png", ".gif", ".webp");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Path dir;

    public Uploads(@Value("${app.uploads-dir}") String dir) {
        this.dir = Path.of(dir).toAbsolutePath().normalize();
        try {
            Files.createDirectories(this.dir);
        } catch (IOException e) {
            throw new IllegalStateException("Не удалось создать каталог для фото: " + dir, e);
        }
    }

    public String save(MultipartFile file) {
        String ext = extOf(file.getOriginalFilename());
        if (!ALLOWED_EXT.contains(ext)) {
            throw new ApiException(400, "Разрешены только изображения: jpg, png, gif, webp");
        }
        String filename = System.currentTimeMillis() + "-" + randomHex(6) + ext;
        Path target = dir.resolve(filename);
        try {
            Files.copy(file.getInputStream(), target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new ApiException(500, "Не удалось сохранить файл");
        }
        return filename;
    }

    public void deleteFiles(List<String> filenames) {
        for (String name : filenames) deleteFile(name);
    }

    public void deleteFile(String filename) {
        if (!isSafeName(filename)) return;
        try {
            Files.deleteIfExists(dir.resolve(filename));
        } catch (IOException e) {
            // незакрытый файл в каталоге не ломает основной сценарий
        }
    }

    private static boolean isSafeName(String filename) {
        return filename != null && filename.matches("[A-Za-z0-9._\\-]+");
    }

    private static String extOf(String original) {
        if (original == null) return "";
        int dot = original.lastIndexOf('.');
        return dot < 0 ? "" : original.substring(dot).toLowerCase(Locale.ROOT);
    }

    private static String randomHex(int bytes) {
        byte[] buf = new byte[bytes];
        RANDOM.nextBytes(buf);
        StringBuilder sb = new StringBuilder(bytes * 2);
        for (byte b : buf) sb.append("%02x".formatted(b));
        return sb.toString();
    }
}
