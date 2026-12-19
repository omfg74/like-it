package ru.likeit.telegram;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import ru.likeit.link.HttpUrls;

/** Куда направить апдейт, не ломая диалог регистрации через /start. */
public final class TelegramRoutes {

    private static final Pattern START = Pattern.compile("^/start(?:@[A-Za-z0-9_]+)?(?:\\s+.*)?$");
    private static final Pattern CANCEL = Pattern.compile("^/cancel(?:@[A-Za-z0-9_]+)?$");
    private static final Pattern DRAFT = Pattern.compile("^/draft(?:@[A-Za-z0-9_]+)?$");

    public enum Kind {
        START,
        CANCEL,
        DRAFT,
        REGISTRATION_TEXT,
        TEXT_LINK,
        PHOTO_LINK,
        PHOTO,
        UNBOUND_PHOTO,
        TITLE_REPLY,
        ALBUM,
        SEVERAL_LINKS,
        UNBOUND_LINK,
        OTHER
    }

    private TelegramRoutes() {
    }

    public static Kind classify(String chatType, String text, String caption, boolean hasPhoto,
                                boolean registrationDialog, boolean bound) {
        return classify(chatType, text, caption, hasPhoto, false, registrationDialog, bound, false);
    }

    public static Kind classify(String chatType, String text, String caption, boolean hasPhoto, boolean album,
                                boolean registrationDialog, boolean bound, boolean awaitingTitle) {
        List<String> urls = HttpUrls.extractUrls(hasPhoto ? caption : text);
        return classifyWithLinks(chatType, text, urls, hasPhoto, album, registrationDialog, bound, awaitingTitle);
    }

    static Kind classifyWithLinks(String chatType, String text, List<String> urls, boolean hasPhoto, boolean album,
                                  boolean registrationDialog, boolean bound, boolean awaitingTitle) {
        String command = text == null ? "" : text.trim();
        if (!"private".equals(chatType)) return Kind.OTHER;
        if (CANCEL.matcher(command).matches()) return Kind.CANCEL;
        if (START.matcher(command).matches()) return Kind.START;
        if (DRAFT.matcher(command).matches()) return Kind.DRAFT;
        if (command.startsWith("/")) return Kind.OTHER;
        if (registrationDialog && !command.isEmpty()) return Kind.REGISTRATION_TEXT;
        if (album) return Kind.ALBUM;
        if (urls.size() > 1) return Kind.SEVERAL_LINKS;
        if (urls.size() == 1) return bound ? (hasPhoto ? Kind.PHOTO_LINK : Kind.TEXT_LINK) : Kind.UNBOUND_LINK;
        if (hasPhoto) return bound ? Kind.PHOTO : Kind.UNBOUND_PHOTO;
        if (awaitingTitle && bound && !command.isEmpty()) return Kind.TITLE_REPLY;
        return Kind.OTHER;
    }

    static List<String> linkTargets(String source, Object rawEntities) {
        if (!(rawEntities instanceof List<?> entities)) return HttpUrls.extractUrls(source);
        StringBuilder plainText = new StringBuilder(source);
        List<String> urls = new ArrayList<>();
        for (Object raw : entities) {
            if (!(raw instanceof Map<?, ?> entity) || !"text_link".equals(entity.get("type"))
                    || !(entity.get("offset") instanceof Number offset)
                    || !(entity.get("length") instanceof Number length)
                    || !(entity.get("url") instanceof String url) || !isWebLink(url)) continue;
            long start = offset.longValue();
            long size = length.longValue();
            if (start < 0 || start >= source.length() || size <= 0 || size > source.length() - start) continue;

            urls.add(url);
            // Смещения Telegram уже в UTF-16. Текст самой гиперссылки не является второй ссылкой.
            plainText.replace((int) start, (int) (start + size), " ".repeat((int) size));
        }
        urls.addAll(HttpUrls.extractUrls(plainText.toString()));
        return List.copyOf(urls);
    }

    private static boolean isWebLink(String value) {
        try {
            URI uri = URI.create(value);
            return uri.getRawAuthority() != null
                    && ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()));
        } catch (IllegalArgumentException e) {
            return false; // Отбросить недействительную внешнюю ссылку; обычный текст остаётся доступен.
        }
    }
}
