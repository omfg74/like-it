package ru.likeit.telegram;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import ru.likeit.data.Store;
import ru.likeit.data.Store.PhotoDraft;
import ru.likeit.data.Uploads;
import ru.likeit.vision.LabelSuggestion;
import ru.likeit.web.ApiException;

/**
 * Одно фото из личного чата. Карточка создаётся только кнопкой,
 * повтор update и второе нажатие не дублируют её и не меняют видимость.
 */
@Service
public class PhotoInbox {

    public static final Duration DRAFT_TTL = Duration.ofHours(24);
    private static final Duration CLOSED_PAYLOAD_RETENTION = Duration.ofDays(7);
    private static final int MAX_TITLE = 300;
    static final int OCR_QUEUE_CAPACITY = 8;

    private static final Logger log = LoggerFactory.getLogger(PhotoInbox.class);

    private final Store store;
    private final Uploads uploads;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final Executor deliveries;
    private final Executor recognition;
    private final ScheduledExecutorService cleanup;
    private final Set<RecognitionKey> inFlight = ConcurrentHashMap.newKeySet();
    private final LabelReader labels;
    private final TelegramDuplicateNotice duplicates;
    private final boolean ownsExecutors;

    @Autowired
    public PhotoInbox(Store store, Uploads uploads, PlatformTransactionManager transactions, Clock clock,
                      LabelReader labels, TelegramDuplicateNotice duplicates) {
        this(store, uploads, transactions, clock, labels, duplicates,
                Executors.newSingleThreadExecutor(runnable -> daemon(runnable, "telegram-photo-delivery")),
                recognitionExecutor(),
                Executors.newSingleThreadScheduledExecutor(runnable -> daemon(runnable, "telegram-photo-cleanup")),
                true);
    }

    PhotoInbox(Store store, Uploads uploads, PlatformTransactionManager transactions, Clock clock,
               LabelReader labels, TelegramDuplicateNotice duplicates, Executor deliveries, Executor recognition,
               ScheduledExecutorService cleanup) {
        this(store, uploads, transactions, clock, labels, duplicates, deliveries, recognition, cleanup, false);
    }

    private PhotoInbox(Store store, Uploads uploads, PlatformTransactionManager transactions, Clock clock,
                       LabelReader labels, TelegramDuplicateNotice duplicates, Executor deliveries, Executor recognition,
                       ScheduledExecutorService cleanup, boolean ownsExecutors) {
        this.store = store;
        this.uploads = uploads;
        this.transactions = new TransactionTemplate(transactions);
        this.clock = clock;
        this.labels = labels;
        this.duplicates = duplicates;
        this.deliveries = deliveries;
        this.recognition = recognition;
        this.cleanup = cleanup;
        this.ownsExecutors = ownsExecutors;
    }

    public record Button(String label, String data) {
    }

    public record Outcome(String text, List<List<Button>> keyboard, String toast, boolean clearMarkup) {
        public static Outcome notice(String text) {
            return new Outcome(text, List.of(), limit(text, 180), false);
        }

        public static Outcome prompt(String text, List<List<Button>> keyboard) {
            return new Outcome(text, keyboard, "", false);
        }

        public static Outcome done(String text) {
            return new Outcome(text, List.of(), limit(text, 180), true);
        }
    }

    public boolean awaitingTitle(long chatId, long telegramId) {
        return store.awaitingPhotoDraft(chatId, telegramId, clock.millis()) != null;
    }

    @PostConstruct
    void startCleanup() {
        cleanup.scheduleWithFixedDelay(() -> runCleanup(this::purgeExpired), 0, 1, TimeUnit.MINUTES);
        cleanup.scheduleWithFixedDelay(() -> runCleanup(this::compactClosed), 0, 1, TimeUnit.DAYS);
    }

    private void runCleanup(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            log.warn("Ошибка очистки фото-черновиков", e);
        }
    }

    public void purgeExpired() {
        for (PhotoDraft draft : store.expiredOpenPhotoDrafts(clock.millis())) {
            discard(draft);
        }
    }

    void compactClosed() {
        store.compactClosedPhotoDrafts(clock.millis() - CLOSED_PAYLOAD_RETENTION.toMillis());
    }

    public boolean replayPhoto(long updateId, long chatId, long telegramId, Consumer<Outcome> deliver) {
        PhotoDraft existing = store.photoDraftByUpdate(updateId);
        if (existing == null) return false;
        if (existing.chatId() == chatId && existing.telegramId() == telegramId) {
            deliveries.execute(() -> deliver.accept(present(existing.id(), telegramId, "")));
        }
        return true;
    }

    public boolean replayTitle(long updateId, long chatId, long telegramId, Consumer<Outcome> deliver) {
        PhotoDraft existing = store.photoDraftByTitleUpdate(chatId, telegramId, updateId);
        if (existing == null) return false;
        deliveries.execute(() -> deliver.accept(present(existing.id(), telegramId, "")));
        return true;
    }

    /** Повторяет кнопки последнего открытого черновика для обработчика личного чата. */
    public boolean recoverLatest(long chatId, long telegramId, Consumer<Outcome> deliver) {
        Long draftId = transactions.execute(status -> {
            long now = clock.millis();
            PhotoDraft draft = store.latestOpenPhotoDraft(chatId, telegramId, now);
            if (draft == null) return null;
            if (draft.title().isBlank() && !draft.awaitingTitle() && store.resumePhotoTitle(draft.id(), now) == 1) {
                store.clearOtherAwaitingTitles(chatId, telegramId, draft.id());
            }
            return draft.id();
        });
        if (draftId == null) return false;
        deliveries.execute(() -> deliver.accept(present(draftId, telegramId, "")));
        return true;
    }

    /** Сохраняет файл сразу, ответ с кнопками уходит вне потока приёма сообщений. */
    public void accept(long updateId, long chatId, long telegramId, long messageId, String caption, byte[] photo,
                       Consumer<Outcome> deliver) {
        if (replayPhoto(updateId, chatId, telegramId, deliver)) return;
        Map<String, Object> user = store.activeUserByTelegram(telegramId);
        if (user == null) {
            deliver.accept(Outcome.notice("Сначала подтвердите регистрацию: отправьте /start."));
            return;
        }
        if (photo == null || photo.length == 0) {
            deliver.accept(Outcome.notice("Не удалось получить фото из Telegram."));
            return;
        }
        String filename;
        try {
            filename = uploads.saveBytes(photo);
        } catch (ApiException e) {
            deliver.accept(Outcome.notice(e.getMessage()));
            return;
        }
        Caption parts = Caption.parse(caption);
        boolean tooLong = parts.title().length() > MAX_TITLE;
        String title = tooLong ? "" : parts.title();
        long userId = ((Number) user.get("id")).longValue();
        long now = clock.millis();
        long id;
        try {
            id = transactions.execute(status -> {
                long draftId = store.insertPhotoDraft(userId, chatId, telegramId, updateId, messageId, filename,
                        title, parts.comment(), now, now + DRAFT_TTL.toMillis());
                if (title.isEmpty()) store.clearOtherAwaitingTitles(chatId, telegramId, draftId);
                return draftId;
            });
        } catch (RuntimeException e) {
            uploads.deleteFile(filename);
            if (e instanceof DataIntegrityViolationException && replayPhoto(updateId, chatId, telegramId, deliver)) {
                return; // тот же update уже зафиксирован
            }
            throw e;
        }
        long draftId = id;
        String note = tooLong ? "Название длиннее 300 символов. Напишите его короче." : "";
        deliveries.execute(() -> deliver.accept(present(draftId, telegramId, note)));
    }

    public void acceptTitle(long updateId, long chatId, long telegramId, String text, Consumer<Outcome> deliver) {
        acceptTitle(updateId, chatId, telegramId, null, text, deliver);
    }

    public void acceptTitleReply(long updateId, long chatId, long telegramId, long replyToMessageId, String text,
                                 Consumer<Outcome> deliver) {
        acceptTitle(updateId, chatId, telegramId, replyToMessageId, text, deliver);
    }

    private void acceptTitle(long updateId, long chatId, long telegramId, Long replyToMessageId, String text,
                             Consumer<Outcome> deliver) {
        String title = normalizeTitle(text);
        if (title.isEmpty()) {
            deliver.accept(Outcome.notice("Напишите название одним сообщением."));
            return;
        }
        if (title.length() > MAX_TITLE) {
            deliver.accept(Outcome.notice("Название длиннее 300 символов. Напишите короче."));
            return;
        }
        boolean explicitReply = replyToMessageId != null;
        Long draftId = transactions.execute(status -> {
            PhotoDraft replay = store.photoDraftByTitleUpdate(chatId, telegramId, updateId);
            if (replay != null) return replay.id();
            long now = clock.millis();
            PhotoDraft draft = explicitReply
                    ? store.openPhotoDraftForReply(chatId, telegramId, replyToMessageId, now)
                    : store.awaitingPhotoDraft(chatId, telegramId, now);
            if (draft == null || draft.updateId() >= updateId) return null;
            if (store.setPhotoTitle(draft.id(), title, updateId, now, explicitReply) != 1) return null;
            return draft.id();
        });
        if (draftId == null) {
            deliver.accept(Outcome.notice(explicitReply
                    ? "Не удалось задать название. Ответьте на исходное фото открытого черновика без ручного названия."
                    : "Нет черновика, который ждёт название. Отправьте одно фото."));
            return;
        }
        deliveries.execute(() -> deliver.accept(present(draftId, telegramId, "")));
    }

    public Outcome onCallback(String chatType, long telegramId, String data) {
        if (!"private".equals(chatType)) return Outcome.notice("Кнопки работают только в личном чате.");
        Action action = Action.parse(data);
        if (action == null) return Outcome.notice("Кнопка устарела.");
        Outcome outcome = transactions.execute(status -> action.save()
                ? saveLocked(telegramId, action)
                : cancelLocked(status, telegramId, action.draftId()));
        if (outcome == null) throw new IllegalStateException("Транзакция фото-черновика не вернула результат");
        return outcome;
    }

    /** Модель не занимает потоки приёма сообщений, доставки и очистки. */
    public void recognizeLater(long draftId, long telegramId, Consumer<Outcome> deliver) {
        PhotoDraft draft = store.photoDraft(draftId);
        if (!canRecognize(draft, telegramId)) {
            deliveries.execute(() -> deliver.accept(present(draftId, telegramId, "")));
            return;
        }
        RecognitionKey key = new RecognitionKey(draft.userId(), draftId);
        if (!inFlight.add(key)) {
            deliveries.execute(() -> deliver.accept(Outcome.notice("Название уже распознаётся.")));
            return;
        }
        try {
            recognition.execute(() -> runRecognition(key, telegramId, deliver));
        } catch (RejectedExecutionException e) {
            inFlight.remove(key);
            deliveries.execute(() -> deliver.accept(Outcome.notice(
                    "Распознавание занято. Попробуйте позже или напишите название одним сообщением.")));
        }
    }

    public Outcome cancelLatest(long updateId, long chatId, long telegramId) {
        // Повтор /cancel не должен выбирать предыдущий черновик или фото, пришедшее позже команды.
        PhotoDraft draft = store.photoDraftBeforeUpdate(chatId, telegramId, updateId);
        if (draft == null) return null;
        return onCallback("private", telegramId, "f:x:" + draft.id());
    }

    @PreDestroy
    void shutdown() {
        if (!ownsExecutors) return;
        cleanup.shutdown();
        if (recognition instanceof ExecutorService service) service.shutdownNow();
        if (deliveries instanceof ExecutorService service) service.shutdown();
    }

    private void runRecognition(RecognitionKey key, long telegramId, Consumer<Outcome> deliver) {
        String failure;
        try {
            failure = recognize(key.draftId(), telegramId);
        } catch (RuntimeException e) {
            log.warn("Ошибка распознавания названия черновика {}", key.draftId(), e);
            failure = "Не удалось распознать название. Попробуйте ещё раз или напишите название.";
        } finally {
            inFlight.remove(key);
        }
        String message = failure;
        deliveries.execute(() -> deliver.accept(recognitionOutcome(key.draftId(), telegramId, message)));
    }

    private boolean canRecognize(PhotoDraft draft, long telegramId) {
        return draft != null && draft.telegramId() == telegramId && "open".equals(draft.status())
                && draft.expiresAt() > clock.millis() && draft.title().isBlank()
                && store.isActivePhotoDraftOwner(draft.userId(), telegramId);
    }

    /** Возвращает сообщение об ошибке OCR, если не удалось получить название. */
    private String recognize(long draftId, long telegramId) {
        PhotoDraft draft = store.photoDraft(draftId);
        if (!canRecognize(draft, telegramId)) return null;
        try {
            byte[] image = uploads.read(draft.filename());
            LabelSuggestion suggestion = labels.recognize(image, null);
            String title = suggestion == null ? "" : normalizeTitle(suggestion.title());
            if (title.isEmpty() || title.length() > MAX_TITLE) {
                return "Не удалось прочитать название. Напишите его одним сообщением.";
            }
            transactions.executeWithoutResult(status -> {
                if (store.isActivePhotoDraftOwner(draft.userId(), telegramId)) {
                    store.fillRecognizedTitle(draftId, title, clock.millis());
                }
            });
            return null;
        } catch (ApiException e) {
            log.info("Распознавание черновика {} не удалось: {}", draftId, e.getMessage());
            return "Не удалось распознать название: " + e.getMessage()
                    + " Черновик на месте — напишите название одним сообщением.";
        }
    }

    private Outcome recognitionOutcome(long draftId, long telegramId, String failure) {
        PhotoDraft draft = store.photoDraft(draftId);
        Outcome refused = refusal(telegramId, draft, true);
        if (refused != null) return refused;
        return failure != null && draft.title().isBlank() ? Outcome.notice(failure) : presentOpen(draft, "");
    }

    private Outcome present(long draftId, long telegramId, String note) {
        PhotoDraft draft = store.photoDraft(draftId);
        Outcome closed = refusal(telegramId, draft, true);
        if (closed != null) return closed;
        return presentOpen(draft, note);
    }

    private Outcome presentOpen(PhotoDraft draft, String note) {
        boolean recognize = draft.title().isBlank() && labels.available();
        String text = promptText(draft, note);
        return Outcome.prompt(text, keyboard(draft, recognize));
    }

    private String promptText(PhotoDraft draft, String note) {
        StringBuilder text = new StringBuilder();
        if (note != null && !note.isBlank()) text.append(note).append("\n\n");
        if (draft.title().isBlank()) {
            text.append(draft.awaitingTitle()
                    ? "Напишите название отдельным сообщением или ответьте на исходное фото."
                    : "Напишите название в ответ на исходное фото.");
        } else {
            text.append("Название: ").append(draft.title());
        }
        if (!draft.comment().isBlank()) text.append("\nЗаметка: ").append(draft.comment());
        if (draft.title().isBlank()) return text.toString();
        if (draft.titleUpdateId() == null) {
            text.append("\nЧтобы заменить название, ответьте на исходное фото");
            text.append(draft.awaitingTitle() ? " или отправьте текст отдельным сообщением." : ".");
        }
        text.append(duplicates.forTitle(draft.userId(), draft.title()));
        return text.toString();
    }

    private static List<List<Button>> keyboard(PhotoDraft draft, boolean recognize) {
        List<List<Button>> rows = new ArrayList<>();
        if (draft.title().isBlank()) {
            if (recognize) rows.add(List.of(new Button("Распознать", "f:v:" + draft.id())));
        } else {
            long version = draft.titleVersion();
            rows.add(List.of(
                    new Button("Сохранить себе", "f:s:" + draft.id() + ":0:" + version),
                    new Button("Опубликовать", "f:s:" + draft.id() + ":1:" + version)));
        }
        rows.add(List.of(new Button("Отменить", "f:x:" + draft.id())));
        return rows;
    }

    private Outcome saveLocked(long telegramId, Action action) {
        long draftId = action.draftId();
        PhotoDraft draft = store.photoDraft(draftId);
        Outcome refusal = refusal(telegramId, draft, true);
        if (refusal != null) return refusal;
        if (draft.title().isBlank()) return Outcome.notice("Сначала напишите название.");
        if (action.titleVersion() == null || action.titleVersion() != draft.titleVersion()) {
            Outcome current = presentOpen(draft, "Кнопка устарела. Проверьте название и выберите действие.");
            return new Outcome(current.text(), current.keyboard(), "Кнопка устарела.", true);
        }
        if (store.claimPhotoDraft(draftId, action.titleVersion(), clock.millis()) != 1) {
            Outcome changed = refusal(telegramId, store.photoDraft(draftId), true);
            return changed == null ? Outcome.notice("Черновик уже изменён.") : changed;
        }
        boolean publish = action.publish();
        long itemId = store.createItem(draft.userId(), draft.title(), draft.comment(), "", "", null, null, publish ? 1 : 0);
        store.update("INSERT INTO photos (item_id, filename) VALUES (?, ?)", itemId, draft.filename());
        if (store.finishPhotoDraft(draftId, itemId) != 1) {
            throw new IllegalStateException("Черновик уже изменён");
        }
        log.info("Фото-черновик {} сохранён как карточка {}, публичная={}", draftId, itemId, publish);
        String text = publish
                ? "Опубликовал «" + draft.title() + "»."
                : "Сохранил себе «" + draft.title() + "». Карточка приватная.";
        return Outcome.done(text);
    }

    private Outcome cancelLocked(TransactionStatus status, long telegramId, long draftId) {
        PhotoDraft draft = store.photoDraft(draftId);
        Outcome refusal = refusal(telegramId, draft, false);
        if (refusal != null) return refusal;
        if (!discard(draft)) {
            status.setRollbackOnly();
            return Outcome.notice("Черновик уже изменён.");
        }
        return Outcome.done("Черновик удалён.");
    }

    private boolean discard(PhotoDraft draft) {
        if (store.markPhotoDraftCancelled(draft.id()) != 1) return false;
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    uploads.deleteFile(draft.filename());
                }
            });
        } else {
            uploads.deleteFile(draft.filename());
        }
        return true;
    }

    /** @param requireActive сохранение и распознавание недоступны выключенному аккаунту. */
    private Outcome refusal(long telegramId, PhotoDraft draft, boolean requireActive) {
        if (draft == null) return Outcome.notice("Черновик не найден.");
        if (draft.telegramId() != telegramId) return Outcome.notice("Это не ваш черновик.");
        boolean saved = "saved".equals(draft.status());
        if ((requireActive || saved) && !store.isActivePhotoDraftOwner(draft.userId(), telegramId)) {
            return Outcome.notice("Привязка Telegram неактивна. Действие недоступно.");
        }
        if (saved) return already(draft);
        if ("cancelled".equals(draft.status())) return Outcome.done("Уже отменено.");
        if (draft.expiresAt() <= clock.millis()) {
            if ("open".equals(draft.status())) discard(draft);
            return Outcome.done("Черновик устарел и удалён.");
        }
        if (!"open".equals(draft.status())) return Outcome.notice("Черновик не найден.");
        return null;
    }

    private Outcome already(PhotoDraft draft) {
        String title = draft.itemId() == null ? null
                : store.savedPhotoDraftTitle(draft.itemId(), draft.userId(), draft.telegramId());
        if (title == null || title.isBlank()) return Outcome.done("Карточка уже сохранена.");
        return Outcome.done("Карточка «" + title + "» уже сохранена.");
    }

    private static String normalizeTitle(String raw) {
        if (raw == null) return "";
        return raw.replace('\r', ' ').replace('\n', ' ').trim().replaceAll("\\s+", " ");
    }

    private static String limit(String text, int max) {
        if (text.length() <= max) return text;
        return text.substring(0, max - 1) + "…";
    }

    static ExecutorService recognitionExecutor() {
        return new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(OCR_QUEUE_CAPACITY),
                runnable -> daemon(runnable, "telegram-photo-ocr"));
    }

    private static Thread daemon(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }

    private record RecognitionKey(long userId, long draftId) {
    }

    private record Caption(String title, String comment) {
        static Caption parse(String raw) {
            if (raw == null || raw.isBlank()) return new Caption("", "");
            String text = raw.replace("\r\n", "\n").replace('\r', '\n').strip();
            int newline = text.indexOf('\n');
            if (newline < 0) return new Caption(normalizeTitle(text), "");
            return new Caption(normalizeTitle(text.substring(0, newline)), text.substring(newline + 1).strip());
        }
    }

    private record Action(boolean save, boolean publish, long draftId, Long titleVersion) {
        static Action parse(String data) {
            if (data == null || !data.startsWith("f:")) return null;
            String[] parts = data.split(":", -1);
            try {
                if (parts.length == 3 && "x".equals(parts[1])) {
                    return new Action(false, false, Long.parseLong(parts[2]), null);
                }
                if ((parts.length == 4 || parts.length == 5) && "s".equals(parts[1])) {
                    boolean publish = "1".equals(parts[3]);
                    if (!publish && !"0".equals(parts[3])) return null;
                    Long version = parts.length == 5 ? Long.parseLong(parts[4]) : null;
                    return new Action(true, publish, Long.parseLong(parts[2]), version);
                }
            } catch (NumberFormatException e) {
                return null;
            }
            return null;
        }
    }
}
