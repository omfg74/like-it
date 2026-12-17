package ru.likeit.web;

import java.util.regex.Pattern;

/** Ссылки карточек: только абсолютные http(s), чтобы javascript: не попал в href. */
public final class HttpLinks {

    /** Хост может быть IDN, поэтому не парсим через java.net.URI — он отвергает кириллицу. */
    private static final Pattern HTTP_URL = Pattern.compile("(?i)^https?://[^/\\s]+.*");

    private HttpLinks() {
    }

    /** Пустая строка допустима. Иначе http/https с хостом, без управляющих символов. */
    public static String require(String raw) {
        String link = raw == null ? "" : raw.trim();
        if (link.isEmpty()) return "";
        if (publicUrl(link).isEmpty()) {
            throw new ApiException(400, "Ссылка должна начинаться с http:// или https://");
        }
        return link;
    }

    /** Безопасная ссылка для отдачи клиенту. Всё остальное — пустая строка, не кликабельно. */
    public static String publicUrl(String raw) {
        if (raw == null) return "";
        String link = raw.trim();
        if (link.isEmpty() || hasForbiddenChar(link)) return "";
        if (!HTTP_URL.matcher(link).matches()) return "";
        return link;
    }

    private static boolean hasForbiddenChar(String link) {
        for (int i = 0; i < link.length(); i++) {
            char c = link.charAt(i);
            if (c <= 0x20 || c == '<' || c == '>' || c == '"' || c == '\'' || c == '\\') return true;
        }
        return false;
    }
}
