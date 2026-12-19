package ru.likeit.telegram;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import ru.likeit.data.ItemDuplicateService;

/** Неблокирующая подсказка к черновику, который ещё можно не сохранять. */
@Component
class TelegramDuplicateNotice {
    private static final Logger log = LoggerFactory.getLogger(TelegramDuplicateNotice.class);
    private static final int MAX_TITLE = 90;

    private final ItemDuplicateService duplicates;

    TelegramDuplicateNotice(ItemDuplicateService duplicates) {
        this.duplicates = duplicates;
    }

    String forTitle(long userId, String title) {
        try {
            var matches = duplicates.suggest(userId, title, null);
            if (matches.isEmpty()) return "";
            String similar = matches.getFirst().title().replaceAll("\\R", " ").strip();
            if (similar.codePointCount(0, similar.length()) > MAX_TITLE) {
                similar = similar.substring(0, similar.offsetByCodePoints(0, MAX_TITLE - 1)) + "…";
            }
            return "\nУже сохраняли? В вашей книжке есть «" + similar + "».";
        } catch (DataAccessException e) {
            log.warn("Не удалось проверить похожие карточки", e);
            return "\nНе удалось проверить похожие карточки.";
        }
    }
}
