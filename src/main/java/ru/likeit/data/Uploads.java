package ru.likeit.data;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import ru.likeit.web.ApiException;

/** Файлы фотографий: сохранение и удаление в каталоге uploads. */
@Component
public class Uploads {

    public static final int MAX_IMAGE_BYTES = 10 * 1024 * 1024;

    private static final Logger log = LoggerFactory.getLogger(Uploads.class);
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

    /** Проверка до записи: расширение и сигнатура файла, без доверия к Content-Type. */
    public void assertImage(MultipartFile file) {
        String ext = extOf(file.getOriginalFilename());
        if (!ALLOWED_EXT.contains(ext)) {
            throw new ApiException(400, "Разрешены только изображения: jpg, png, gif, webp");
        }
        byte[] data;
        try {
            data = file.getBytes();
        } catch (IOException e) {
            throw new ApiException(500, "Не удалось прочитать файл");
        }
        if (!isAllowedImage(ext, data)) {
            throw new ApiException(400, "Файл не похож на изображение");
        }
    }

    public String save(MultipartFile file) {
        assertImage(file);
        try {
            return saveBytes(file.getBytes());
        } catch (IOException e) {
            throw new ApiException(500, "Не удалось прочитать файл");
        }
    }

    /** Сохраняет уже проверенные байты изображения в обычное хранилище карточек. */
    public String saveBytes(byte[] data) {
        if (data == null || data.length == 0) throw new ApiException(400, "Файл не похож на изображение");
        if (data.length > MAX_IMAGE_BYTES) throw new ApiException(400, "Файл слишком большой (максимум 10 МБ)");
        String ext = imageExtension(data);
        if (ext == null) throw new ApiException(400, "Файл не похож на изображение");
        String filename = System.currentTimeMillis() + "-" + randomHex(6) + ext;
        Path staging = null;
        try {
            staging = Files.createTempFile(dir, ".upload-", ".tmp");
            Files.write(staging, data);
            Files.move(staging, dir.resolve(filename));
            return filename;
        } catch (IOException e) {
            if (staging != null) deleteFile(staging.getFileName().toString());
            log.warn("Ошибка записи фотографии", e);
            throw new ApiException(500, "Не удалось сохранить файл");
        }
    }

    /** Расширение по сигнатуре файла. null — это не jpeg, png, gif и не webp. */
    public static String imageExtension(byte[] data) {
        if (data == null) return null;
        if (isAllowedImage(".jpg", data)) return ".jpg";
        if (isAllowedImage(".png", data)) return ".png";
        if (isAllowedImage(".gif", data)) return ".gif";
        if (isAllowedImage(".webp", data)) return ".webp";
        return null;
    }

    public static String contentType(String extension) {
        return switch (extension) {
            case ".jpg", ".jpeg" -> "image/jpeg";
            case ".png" -> "image/png";
            case ".gif" -> "image/gif";
            case ".webp" -> "image/webp";
            default -> throw new IllegalArgumentException("Неизвестное расширение изображения");
        };
    }

    public void deleteFiles(List<String> filenames) {
        for (String name : filenames) deleteFile(name);
    }

    public byte[] read(String filename) {
        if (!isSafeName(filename)) throw new ApiException(404, "Фото не найдено");
        Path target = dir.resolve(filename).normalize();
        if (!target.startsWith(dir)) throw new ApiException(404, "Фото не найдено");
        if (!Files.isRegularFile(target)) throw new ApiException(404, "Фото не найдено");
        try {
            return Files.readAllBytes(target);
        } catch (IOException e) {
            throw new ApiException(500, "Не удалось прочитать фото");
        }
    }

    public void deleteFile(String filename) {
        if (!isSafeName(filename)) return;
        try {
            Files.deleteIfExists(dir.resolve(filename));
        } catch (IOException e) {
            log.warn("Не удалось удалить файл фото {}", filename, e);
        }
    }

    private static boolean isSafeName(String filename) {
        return filename != null && !filename.equals(".") && !filename.equals("..")
                && filename.matches("[A-Za-z0-9._\\-]+");
    }

    static boolean isAllowedImage(String ext, byte[] data) {
        if (data == null) return false;
        return switch (ext) {
            case ".jpg", ".jpeg" -> startsWith(data, new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF});
            case ".png" -> startsWith(data, new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A});
            case ".gif" -> startsWith(data, new byte[] {'G', 'I', 'F', '8', '7', 'a'})
                    || startsWith(data, new byte[] {'G', 'I', 'F', '8', '9', 'a'});
            case ".webp" -> data.length >= 12
                    && startsWith(data, new byte[] {'R', 'I', 'F', 'F'})
                    && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P';
            default -> false;
        };
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        if (data.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) return false;
        }
        return true;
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
