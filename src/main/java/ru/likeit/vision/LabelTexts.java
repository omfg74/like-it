package ru.likeit.vision;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Разбор JSON, который модель вернула в content. Нечитаемый текст не подменяется догадкой. */
public final class LabelTexts {

    static final int MAX_TITLE = 300;
    private static final int MAX_TAGS = 10;
    private static final int MAX_TAG_LENGTH = 30;

    private LabelTexts() {
    }

    public static LabelSuggestion parse(ObjectMapper mapper, String body) {
        JsonNode root = readTree(mapper, body);
        JsonNode content = root.path("choices").path(0).path("message").path("content");
        if (content.isMissingNode() || content.isNull()) throw bad();
        String json = jsonObject(contentText(content));
        if (json == null) throw bad();
        JsonNode obj = readTree(mapper, json);
        if (!obj.isObject()) throw bad();
        String title = textField(obj, "title");
        String brand = textField(obj, "brand");
        List<String> tags = tags(obj.get("tags"));
        String suggested = suggestTitle(title, brand);
        return new LabelSuggestion(suggested, tags, !suggested.isEmpty() || !tags.isEmpty());
    }

    /** Бренд входит в предложенное название. Отдельного поля карточки нет. */
    static String suggestTitle(String title, String brand) {
        String name = title == null ? "" : title;
        String maker = brand == null ? "" : brand;
        if (maker.isEmpty()) return name;
        if (name.isEmpty()) return maker;
        if (name.toLowerCase(Locale.ROOT).contains(maker.toLowerCase(Locale.ROOT))) return name;
        String combined = maker + " " + name;
        if (combined.length() > MAX_TITLE) throw bad();
        return combined;
    }

    private static JsonNode readTree(ObjectMapper mapper, String body) {
        try {
            return mapper.readTree(body);
        } catch (Exception e) {
            throw bad();
        }
    }

    private static String contentText(JsonNode content) {
        if (content.isTextual()) return content.asText();
        if (!content.isArray()) return null;
        StringBuilder text = new StringBuilder();
        for (JsonNode part : content) {
            if (part.isTextual()) {
                text.append(part.asText());
            } else if (part.path("text").isTextual()) {
                text.append(part.path("text").asText());
            }
        }
        return text.toString();
    }

    private static String jsonObject(String text) {
        if (text == null) return null;
        String source = text.trim();
        if (source.startsWith("```")) {
            int nl = source.indexOf('\n');
            if (nl < 0) return null;
            source = source.substring(nl + 1).trim();
            if (source.endsWith("```")) source = source.substring(0, source.length() - 3).trim();
        }
        int start = source.indexOf('{');
        int end = source.lastIndexOf('}');
        if (start < 0 || end <= start) return null;
        return source.substring(start, end + 1);
    }

    private static String textField(JsonNode obj, String name) {
        JsonNode node = obj.get(name);
        if (node == null || node.isNull()) return "";
        if (!node.isTextual()) throw bad();
        String value = node.asText().trim().replaceAll("\\s+", " ");
        if (value.length() > MAX_TITLE) throw bad();
        return value;
    }

    /** Те же пределы, что у тегов карточки: нижний регистр, до 30 символов, не больше 10. */
    private static List<String> tags(JsonNode node) {
        if (node == null || node.isNull()) return List.of();
        if (!node.isArray()) throw bad();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (JsonNode tag : node) {
            if (!tag.isTextual()) throw bad();
            String value = tag.asText().trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
            if (value.isEmpty() || value.length() > MAX_TAG_LENGTH) continue;
            out.add(value);
            if (out.size() >= MAX_TAGS) break;
        }
        return List.copyOf(out);
    }

    private static VisionFailure bad() {
        return new VisionFailure(VisionFailure.Kind.BAD_RESPONSE, "Модель вернула некорректный ответ");
    }
}
