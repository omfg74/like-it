package ru.likeit.telegram;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import ru.likeit.data.Store;
import ru.likeit.data.Uploads;
import ru.likeit.link.HttpUrls;
import ru.likeit.link.LinkFetchException;
import ru.likeit.link.LinkMetadata;
import ru.likeit.link.LinkPreview;
import ru.likeit.web.ApiException;
import ru.likeit.web.HttpLinks;

/**
 * Черновик карточки по одной ссылке. Карточка появляется только после «Сохранить»,
 * повторное нажатие не создаёт вторую.
 */
@Service
public class LinkInbox {

    public static final Duration DRAFT_TTL = Duration.ofMinutes(30);

    private static final Logger log = LoggerFactory.getLogger(LinkInbox.class);
    private static final Duration KEEP_FINISHED = Duration.ofDays(7);
    private static final int MESSAGE_MAX = 4000;

    private final Store store;
    private final Uploads uploads;
    private final LinkMetadata pages;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final TelegramDuplicateNotice duplicates;

    public LinkInbox(Store store, Uploads uploads, LinkMetadata pages,
                     PlatformTransactionManager transactions, Clock clock, TelegramDuplicateNotice duplicates) {
        this.store = store;
        this.uploads = uploads;
        this.pages = pages;
        this.transactions = new TransactionTemplate(transactions);
        this.clock = clock;
        this.duplicates = duplicates;
    }

    public record Button(String label, String data) {
    }

    public record Outcome(Long draftId, String text, byte[] photo, String photoFileName,
                          List<Button> buttons, String toast) {
        public static Outcome notice(String text) {
            return new Outcome(null, text, null, null, List.of(), "");
        }
    }

    /** Текст с одной ссылкой: читаем страницу и показываем черновик, карточку не создаём. */
    public Outcome acceptText(long telegramId, String rawUrl) {
        Map<String, Object> user = requireActive(telegramId);
        String url = HttpLinks.require(rawUrl);
        LinkPreview preview = pages.load(url);
        long userId = ((Number) user.get("id")).longValue();
        return storePageDraft(telegramId, userId, preview);
    }

    /** Фото с ссылкой в подписи. Страницу не запрашиваем, берём присланные байты. */
    public Outcome acceptPhoto(long telegramId, String rawUrl, byte[] photo) {
        Map<String, Object> user = requireActive(telegramId);
        String url = HttpLinks.require(rawUrl);
        if (photo == null || photo.length == 0) {
            return Outcome.notice("Не удалось получить фото из Telegram.");
        }
        if (photo.length > Uploads.MAX_IMAGE_BYTES) {
            return Outcome.notice("Фото слишком большое (максимум 10 МБ). Страницу не открывал.");
        }
        String ext = Uploads.imageExtension(photo);
        if (ext == null) {
            return Outcome.notice("Файл не похож на изображение. Страницу не открывал.");
        }
        long userId = ((Number) user.get("id")).longValue();
        String title = HttpUrls.domainTitle(url);
        String note = "Беру фото из сообщения и не открываю страницу.";
        return storeDraft(telegramId, userId, url, title, "", photo, ext, note);
    }

    public Outcome onCallback(String chatType, long telegramId, String data) {
        if (!"private".equals(chatType)) return Outcome.notice("Кнопки работают только в личном чате.");
        Action action = Action.parse(data);
        if (action == null) return Outcome.notice("Кнопка устарела.");
        Outcome outcome = transactions.execute(status -> action.save()
                ? confirmLocked(status, telegramId, action.draftId())
                : cancelLocked(status, telegramId, action.draftId()));
        if (outcome == null) throw new IllegalStateException("Транзакция черновика не вернула результат");
        return outcome;
    }

    /** Отправка в Telegram после фиксации транзакции. Сбой отправки карточку не откатывает. */
    public void deliverAfterCommit(Outcome outcome, Consumer<Outcome> sender) {
        try {
            sender.accept(outcome);
        } catch (RuntimeException e) {
            log.warn("Ответ Telegram не отправлен, запись карточки не отменяется: {}", e.getClass().getSimpleName());
        }
    }

    public void discardUnsent(long draftId) {
        store.deleteOpenLinkDraft(draftId);
    }

    private Outcome storePageDraft(long telegramId, long userId, LinkPreview preview) {
        String url = preview.url();
        String domain = HttpUrls.domainTitle(url);
        if (!preview.fetched()) {
            String note = "Не удалось открыть страницу: " + preview.error() + "\nМожно сохранить только ссылку.";
            return storeDraft(telegramId, userId, url, domain, "", null, null, note);
        }
        String title = preview.title().isBlank() ? domain : preview.title();
        boolean haveImage = preview.imageStatus() == LinkPreview.ImageStatus.PRESENT;
        byte[] image = haveImage ? preview.image() : null;
        String ext = haveImage ? preview.imageExtension() : null;
        String note = pageNote(preview, domain);
        if (!preview.title().isBlank()) note += duplicates.forTitle(userId, title);
        return storeDraft(telegramId, userId, url, title, preview.description(), image, ext, note);
    }

    private static String pageNote(LinkPreview preview, String domain) {
        StringBuilder note = new StringBuilder("Нашёл на странице.");
        if (preview.title().isBlank()) note.append(" Названия не было, подставил домен ").append(domain).append('.');
        if (preview.description().isBlank()) note.append(" Описания на странице нет.");
        if (preview.imageStatus() == LinkPreview.ImageStatus.ABSENT) note.append(" Фото на странице нет.");
        if (preview.imageStatus() == LinkPreview.ImageStatus.REJECTED
                || preview.imageStatus() == LinkPreview.ImageStatus.UNAVAILABLE) {
            note.append(" Фото не удалось взять: ").append(preview.imageError());
        }
        return note.toString();
    }

    private Outcome storeDraft(long telegramId, long userId, String url, String title, String comment,
                               byte[] image, String ext, String note) {
        if (title.isBlank()) throw new LinkFetchException("Ссылка некорректна");
        long now = clock.millis();
        store.purgeFinishedLinkDrafts(now - KEEP_FINISHED.toMillis());
        long id = store.insertLinkDraft(telegramId, userId, url, title, comment == null ? "" : comment,
                image, ext, now, now + DRAFT_TTL.toMillis());
        String text = message(note, title, comment, url);
        List<Button> buttons = List.of(
                new Button("Сохранить", "s:" + id),
                new Button("Отмена", "c:" + id));
        String fileName = ext == null ? null : "preview" + ext;
        return new Outcome(id, text, image, fileName, buttons, "");
    }

    private Outcome confirmLocked(TransactionStatus status, long telegramId, long draftId) {
        Refusal refusal = refusal(telegramId, draftId);
        if (refusal != null) return refusal.outcome();
        Store.LinkDraft draft = store.linkDraft(draftId);
        String filename = null;
        try {
            long itemId = store.createItem(draft.userId(), draft.title(), draft.comment(), draft.sourceUrl(),
                    "", null, null, 0);
            if (draft.image() != null) {
                filename = uploads.saveBytes(draft.image());
                store.update("INSERT INTO photos (item_id, filename) VALUES (?, ?)", itemId, filename);
            }
            if (store.markLinkDraftSaved(draftId, itemId) != 1) {
                throw new IllegalStateException("Черновик уже изменён");
            }
            log.info("Черновик {} сохранён как приватная карточка {}", draftId, itemId);
            return saved(draft.title());
        } catch (RuntimeException e) {
            if (filename != null) uploads.deleteFile(filename);
            if (e instanceof ApiException || e instanceof IllegalStateException) {
                status.setRollbackOnly();
                log.warn("Черновик {} не сохранился: {}", draftId, e.getMessage());
                return retry();
            }
            throw e;
        }
    }

    private Outcome cancelLocked(TransactionStatus status, long telegramId, long draftId) {
        Refusal refusal = refusal(telegramId, draftId);
        if (refusal != null) return refusal.outcome();
        if (store.markLinkDraftCancelled(draftId) != 1) {
            status.setRollbackOnly();
            return Outcome.notice("Черновик уже изменён.");
        }
        return Outcome.notice("Не сохраняю.");
    }

    /** Отказ до изменения черновика: чужой, неактивная привязка, уже закрыт или протух. */
    private Refusal refusal(long telegramId, long draftId) {
        Store.LinkDraft draft = store.linkDraft(draftId);
        if (draft == null) return new Refusal(Outcome.notice("Черновик не найден."));
        if (draft.telegramId() != telegramId) return new Refusal(Outcome.notice("Это не ваш черновик."));
        Map<String, Object> user = store.activeUserByTelegram(telegramId);
        if (user == null || ((Number) user.get("id")).longValue() != draft.userId()) {
            return new Refusal(Outcome.notice("Привязка Telegram неактивна. Карточка не сохранена."));
        }
        if ("saved".equals(draft.status())) {
            return new Refusal(Outcome.notice("Карточка «" + draft.title() + "» уже сохранена."));
        }
        if ("cancelled".equals(draft.status())) return new Refusal(Outcome.notice("Уже отменено."));
        if (draft.expiresAt() <= clock.millis()) {
            return new Refusal(Outcome.notice("Черновик устарел. Отправьте ссылку ещё раз."));
        }
        if (!"open".equals(draft.status())) return new Refusal(Outcome.notice("Черновик не найден."));
        return null;
    }

    private static Outcome saved(String title) {
        String text = "Сохранил приватную карточку «" + title + "».";
        return new Outcome(null, text, null, null, List.of(), limit(text, 180));
    }

    private static Outcome retry() {
        String text = "Не удалось сохранить карточку. Нажмите «Сохранить» ещё раз.";
        return new Outcome(null, text, null, null, List.of(), limit(text, 180));
    }

    private Map<String, Object> requireActive(long telegramId) {
        Map<String, Object> user = store.activeUserByTelegram(telegramId);
        if (user == null) throw new ApiException(403, "Сначала подтвердите регистрацию: отправьте /start.");
        return user;
    }

    private static String message(String note, String title, String comment, String url) {
        StringBuilder text = new StringBuilder();
        text.append(note).append("\n\n");
        text.append("Ссылка: ").append(url).append('\n');
        text.append("Название: ").append(title).append('\n');
        if (comment != null && !comment.isBlank()) text.append("Описание: ").append(comment).append('\n');
        text.append("\nСохранить приватную карточку?");
        return limit(text.toString(), MESSAGE_MAX);
    }

    private static String limit(String text, int max) {
        if (text.length() <= max) return text;
        return text.substring(0, max - 1) + "…";
    }

    private record Refusal(Outcome outcome) {
    }

    private record Action(boolean save, long draftId) {
        static Action parse(String data) {
            if (data == null || data.length() < 3 || data.charAt(1) != ':') return null;
            boolean save = data.charAt(0) == 's';
            boolean cancel = data.charAt(0) == 'c';
            if (!save && !cancel) return null;
            try {
                return new Action(save, Long.parseLong(data.substring(2)));
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }
}
