package ru.likeit.telegram;

import java.util.List;

import ru.likeit.link.HttpUrls;

/** Куда направить апдейт, не ломая диалог регистрации через /start. */
public final class TelegramRoutes {

    public enum Kind {
        START,
        CANCEL,
        REGISTRATION_TEXT,
        TEXT_LINK,
        PHOTO_LINK,
        SEVERAL_LINKS,
        UNBOUND_LINK,
        OTHER
    }

    private TelegramRoutes() {
    }

    public static Kind classify(String chatType, String text, String caption, boolean hasPhoto,
                                boolean registrationDialog, boolean bound) {
        String command = text == null ? "" : text.trim();
        if (command.startsWith("/cancel")) return Kind.CANCEL;
        if (command.startsWith("/start")) return Kind.START;
        if (registrationDialog) return Kind.REGISTRATION_TEXT;
        String source = hasPhoto ? (caption == null ? "" : caption) : command;
        List<String> urls = HttpUrls.extractUrls(source);
        if (!"private".equals(chatType)) return Kind.OTHER;
        if (urls.size() > 1) return Kind.SEVERAL_LINKS;
        if (urls.size() != 1) return Kind.OTHER;
        if (!bound) return Kind.UNBOUND_LINK;
        return hasPhoto ? Kind.PHOTO_LINK : Kind.TEXT_LINK;
    }
}
