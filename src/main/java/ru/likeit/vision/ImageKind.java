package ru.likeit.vision;

import ru.likeit.web.ApiException;

/** Фактический тип файла для распознавания: JPEG, PNG или WebP, не больше 10 МБ. */
public final class ImageKind {

    public static final int MAX_BYTES = 10 * 1024 * 1024;

    private ImageKind() {
    }

    public static void checkLength(int length) {
        if (length <= 0) throw new ApiException(400, "Файл пустой");
        if (length > MAX_BYTES) throw new ApiException(400, "Файл слишком большой (максимум 10 МБ)");
    }

    /** Медиатип по сигнатуре или исключение, если это не поддерживаемое изображение. */
    public static String require(byte[] data) {
        checkLength(data == null ? 0 : data.length);
        String media = mediaType(data);
        if (media == null) {
            throw new ApiException(400, "Для распознавания нужен файл JPEG, PNG или WebP");
        }
        return media;
    }

    public static String mediaType(byte[] data) {
        if (data == null) return null;
        if (starts(data, new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF})) return "image/jpeg";
        if (starts(data, new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A})) return "image/png";
        if (data.length >= 12
                && starts(data, new byte[] {'R', 'I', 'F', 'F'})
                && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P') {
            return "image/webp";
        }
        return null;
    }

    private static boolean starts(byte[] data, byte[] prefix) {
        if (data.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) return false;
        }
        return true;
    }
}
