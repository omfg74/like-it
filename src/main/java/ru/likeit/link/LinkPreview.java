package ru.likeit.link;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import ru.likeit.data.Uploads;

/** Результат чтения страницы. Пустые поля и ошибка загрузки здесь разные состояния. */
public record LinkPreview(
        boolean fetched,
        String url,
        String error,
        String title,
        String description,
        ImageStatus imageStatus,
        String imageError,
        byte[] image,
        String imageExtension) {

    public enum ImageStatus {
        PRESENT, ABSENT, REJECTED, UNAVAILABLE
    }

    public static LinkPreview failed(String url, String error) {
        return new LinkPreview(false, url, error, "", "", null, "", null, null);
    }

    public static LinkPreview page(String url, String title, String description, ImagePart image) {
        return new LinkPreview(true, url, "", title, description, image.status(), image.error(),
                image.bytes(), image.extension());
    }

    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("fetched", fetched);
        out.put("url", url);
        if (!fetched) {
            out.put("error", error);
            return out;
        }
        out.put("title", title);
        out.put("description", description);
        out.put("image_status", imageStatus.name().toLowerCase(Locale.ROOT));
        if (imageStatus == ImageStatus.PRESENT) {
            out.put("image", Map.of(
                    "content_type", Uploads.contentType(imageExtension),
                    "base64", Base64.getEncoder().encodeToString(image)));
        } else if (imageError != null && !imageError.isBlank()) {
            out.put("image_error", imageError);
        }
        return out;
    }

    public record ImagePart(ImageStatus status, String error, byte[] bytes, String extension) {
        public static ImagePart absent() {
            return new ImagePart(ImageStatus.ABSENT, "", null, null);
        }

        public static ImagePart present(byte[] bytes, String extension) {
            return new ImagePart(ImageStatus.PRESENT, "", bytes, extension);
        }

        public static ImagePart rejected(String error) {
            return new ImagePart(ImageStatus.REJECTED, error, null, null);
        }

        public static ImagePart unavailable(String error) {
            return new ImagePart(ImageStatus.UNAVAILABLE, error, null, null);
        }
    }
}
