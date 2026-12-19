package ru.likeit.telegram;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import ru.likeit.data.Store;
import ru.likeit.data.Uploads;
import ru.likeit.web.ApiException;

/**
 * Telegram-бот для обязательной привязки аккаунта при регистрации.
 * Long polling вместо webhook — работает за NAT без публичного адреса.
 * Аккаунт создаётся на сайте (неактивным), сайт показывает код подтверждения;
 * в боте: /start → логин и код с сайта в любом порядке — бот связывает telegram_id
 * с аккаунтом и активирует его. Без кода с сайта активация невозможна.
 */
@Component
public class TelegramBot {

    private static final Logger log = LoggerFactory.getLogger(TelegramBot.class);

    private static final URI API_ORIGIN = URI.create("https://api.telegram.org");
    private static final Duration API_TIMEOUT = Duration.ofSeconds(35);
    private static final Duration PHOTO_TIMEOUT = Duration.ofSeconds(20);
    private static final int MAX_FILE_INFO_BYTES = 64 * 1024;

    private final Store store;
    private final LinkInbox links;
    private final PhotoInbox photos;
    private final TelegramLinks accountLinks;
    private final ObjectMapper mapper;

    /** Диалог привязки по chatId: логин и код подтверждения, вводятся в любом порядке. */
    private record Pending(String login, String code) {}

    private final Map<Long, Pending> dialogs = new ConcurrentHashMap<>();

    /** Код подтверждения: 6 символов из алфавита без похожих знаков, дефис необязателен. */
    private static final java.util.regex.Pattern CODE_PATTERN =
            java.util.regex.Pattern.compile("^([A-Z2-9]{3})-?([A-Z2-9]{3})$");

    private final String botToken;
    private final URI apiOrigin;
    private final Duration photoTimeout;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private record RunningBot(String username, Thread thread) {}

    private volatile RunningBot running;

    @Autowired
    public TelegramBot(Store store,
                       LinkInbox links,
                       PhotoInbox photos,
                       TelegramLinks accountLinks,
                       ObjectMapper mapper,
                       @Value("${app.telegram.bot-token:}") String botToken) {
        this(store, links, photos, accountLinks, mapper, botToken, API_ORIGIN, PHOTO_TIMEOUT);
    }

    /** Подмена адреса и дедлайна для тестов без обращения к Telegram. */
    TelegramBot(Store store, LinkInbox links, PhotoInbox photos, TelegramLinks accountLinks,
                ObjectMapper mapper, String botToken, URI apiOrigin, Duration photoTimeout) {
        this.store = store;
        this.links = links;
        this.photos = photos;
        this.accountLinks = accountLinks;
        this.mapper = mapper;
        this.botToken = botToken == null ? "" : botToken.trim();
        this.apiOrigin = apiOrigin;
        this.photoTimeout = photoTimeout;
    }

    public boolean isConfigured() {
        return !botToken.isEmpty();
    }

    /** Имя из getMe только у запущенного бота — для ссылок t.me/&lt;username&gt;. */
    public String botUsername() {
        RunningBot bot = running;
        return bot != null && bot.thread().isAlive() ? bot.username() : null;
    }

    @PostConstruct
    void start() {
        if (!isConfigured()) {
            log.info("TELEGRAM_BOT_TOKEN не задан — привязка Telegram и регистрация недоступны");
            return;
        }
        Map<String, Object> me = castMap(call("getMe", Map.of()));
        if (me == null || !(me.get("username") instanceof String username) || username.isBlank()) {
            log.error("Не удалось подключиться к Telegram (getMe) — бот не запущен");
            return;
        }

        Thread thread = new Thread(this::pollLoop, "telegram-bot");
        thread.setDaemon(true);
        thread.start();
        running = new RunningBot(username, thread);
        log.info("Telegram-бот запущен: @{}", username);
    }

    @PreDestroy
    void stop() {
        RunningBot bot = running;
        running = null;
        if (bot != null) bot.thread().interrupt();
        http.shutdownNow();
    }

    /** Цикл long polling: getUpdates с ожиданием 25 секунд. */
    private void pollLoop() {
        long offset = 0;
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Object result = call("getUpdates",
                        Map.of("offset", offset, "timeout", 25,
                                "allowed_updates", List.of("message", "callback_query")));
                if (result != null) {
                    List<Map<String, Object>> updates = castList(result);
                    for (Map<String, Object> update : updates) {
                        if (Thread.currentThread().isInterrupted()) return;
                        offset = Math.max(offset, ((Number) update.get("update_id")).longValue() + 1);
                        handleUpdate(update);
                    }
                } else {
                    Thread.sleep(5000);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.warn("Ошибка цикла Telegram-бота: {}", e.getMessage());
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void handleUpdate(Map<String, Object> update) {
        if (update.get("callback_query") instanceof Map<?, ?> raw) {
            handleCallback(castMap(raw));
            return;
        }
        handleMessage(update);
    }

    @SuppressWarnings("unchecked")
    private void handleMessage(Map<String, Object> update) {
        Map<String, Object> message = (Map<String, Object>) update.get("message");
        if (message == null) return;
        String rawText = message.get("text") instanceof String value ? value : "";
        String text = rawText.trim();
        Map<String, Object> chat = (Map<String, Object>) message.get("chat");
        Map<String, Object> from = (Map<String, Object>) message.get("from");
        if (chat == null || !"private".equals(chat.get("type")) || from == null) return;

        long chatId = ((Number) chat.get("id")).longValue();
        long telegramId = ((Number) from.get("id")).longValue();
        String caption = message.get("caption") instanceof String value ? value : "";
        boolean hasPhoto = message.get("photo") instanceof List<?> photos && !photos.isEmpty();
        boolean album = message.get("media_group_id") != null;
        boolean bound = store.activeUserByTelegram(telegramId) != null;
        boolean explicitReply = message.containsKey("reply_to_message") || message.containsKey("external_reply")
                || message.containsKey("reply_to_story");
        boolean acceptsTitle = bound && !hasPhoto && !text.isEmpty()
                && (explicitReply || photos.awaitingTitle(chatId, telegramId));
        List<String> urls = hasPhoto
                ? TelegramRoutes.linkTargets(caption, message.get("caption_entities"))
                : TelegramRoutes.linkTargets(rawText, message.get("entities"));
        TelegramRoutes.Kind kind = TelegramRoutes.classifyWithLinks(
                String.valueOf(chat.getOrDefault("type", "")), text, urls, hasPhoto, album,
                dialogs.containsKey(chatId), bound, acceptsTitle);
        long updateId = ((Number) update.get("update_id")).longValue();
        switch (kind) {
            case START -> beginStart(chatId, telegramId, text, from);
            case CANCEL -> cancelCurrent(updateId, chatId, telegramId);
            case DRAFT -> recoverPhotoDraft(chatId, telegramId, bound);
            case REGISTRATION_TEXT -> continueRegistration(chatId, telegramId, text, from);
            case UNBOUND_LINK, UNBOUND_PHOTO -> send(chatId, unboundText());
            case SEVERAL_LINKS -> send(chatId, "Отправьте одну ссылку отдельным сообщением.");
            case TEXT_LINK -> acceptPageLink(chatId, telegramId, urls.getFirst());
            case PHOTO_LINK -> acceptPhotoLink(chatId, telegramId, urls.getFirst(), message.get("photo"));
            case PHOTO -> acceptPlainPhoto(updateId, chatId, telegramId, messageId(message), caption.trim(),
                    message.get("photo"));
            case TITLE_REPLY -> acceptPhotoTitle(updateId, chatId, telegramId, text, explicitReply, message);
            case ALBUM -> send(chatId, "Альбом пока не сохраняю. Отправьте одно фото.");
            case OTHER -> {
                if (!bound || !photos.replayTitle(updateId, chatId, telegramId, outcome -> sendKeyboard(chatId, outcome))) {
                    send(chatId, bound ? "Отправьте одно фото. Подпись станет названием. Последний черновик — /draft."
                            : "Отправьте /start, чтобы подтвердить регистрацию.");
                }
            }
        }
    }

    private void beginStart(long chatId, long telegramId, String text, Map<String, Object> from) {
        String payload = startPayload(text);
        if (!payload.isEmpty()) {
            dialogs.remove(chatId);
            String username = from.get("username") instanceof String value ? value : "";
            send(chatId, accountLinks.consume(payload, telegramId, username));
            return;
        }
        if (store.activeUserByTelegram(telegramId) != null) {
            send(chatId, "Аккаунт уже привязан. Отправьте одно фото — подпись станет названием. "
                    + "Чтобы снова открыть последний фото-черновик, отправьте /draft.");
            return;
        }
        beginRegistration(chatId);
    }

    private static String startPayload(String text) {
        String[] parts = text.split("\\s+", 2);
        return parts.length == 2 ? parts[1] : "";
    }

    private void cancelCurrent(long updateId, long chatId, long telegramId) {
        dialogs.remove(chatId);
        PhotoInbox.Outcome cancelled = photos.cancelLatest(updateId, chatId, telegramId);
        if (cancelled != null) {
            sendKeyboard(chatId, cancelled);
            return;
        }
        send(chatId, "Отменил. Когда будете готовы — отправьте /start заново.");
    }

    private void recoverPhotoDraft(long chatId, long telegramId, boolean bound) {
        if (!bound) {
            send(chatId, unboundText());
            return;
        }
        if (!photos.recoverLatest(chatId, telegramId, outcome -> sendKeyboard(chatId, outcome))) {
            send(chatId, "Нет фото-черновика. Отправьте одно фото.");
        }
    }

    private static String unboundText() {
        return "Этот Telegram не привязан. Для новой регистрации отправьте /start и код с сайта. "
                + "Если аккаунт уже есть — на сайте нажмите «Привязать Telegram».";
    }

    private void acceptPhotoTitle(long updateId, long chatId, long telegramId, String text, boolean explicitReply,
                                  Map<String, Object> message) {
        if (!explicitReply) {
            photos.acceptTitle(updateId, chatId, telegramId, text, outcome -> sendKeyboard(chatId, outcome));
            return;
        }
        Long originalId = repliedPhotoId(message.get("reply_to_message"), chatId, telegramId);
        if (originalId == null) {
            send(chatId, "Ответьте названием на своё исходное фото, а не на сообщение бота.");
            return;
        }
        photos.acceptTitleReply(updateId, chatId, telegramId, originalId, text, outcome -> sendKeyboard(chatId, outcome));
    }

    private static Long repliedPhotoId(Object value, long chatId, long telegramId) {
        Map<String, Object> original = castMap(value);
        if (original == null || !(original.get("photo") instanceof List<?> originalPhotos) || originalPhotos.isEmpty()) {
            return null;
        }
        Map<String, Object> chat = castMap(original.get("chat"));
        Map<String, Object> from = castMap(original.get("from"));
        if (chat == null || !(chat.get("id") instanceof Number originalChat) || originalChat.longValue() != chatId
                || from == null || !(from.get("id") instanceof Number sender) || sender.longValue() != telegramId) {
            return null;
        }
        return messageId(original);
    }

    private static Long messageId(Map<String, Object> message) {
        Object value = message.get("message_id");
        if (!(value instanceof Integer || value instanceof Long)) return null;
        long id = ((Number) value).longValue();
        return id > 0 ? id : null;
    }

    private void acceptPlainPhoto(long updateId, long chatId, long telegramId, Long messageId, String caption,
                                  Object rawPhotos) {
        try {
            if (photos.replayPhoto(updateId, chatId, telegramId, outcome -> sendKeyboard(chatId, outcome))) return;
            if (messageId == null) {
                send(chatId, "Не удалось определить исходное сообщение. Отправьте фото ещё раз.");
                return;
            }
            String fileId = largestPhotoId(rawPhotos);
            if (fileId == null) {
                send(chatId, "Не удалось прочитать фото.");
                return;
            }
            byte[] photo = downloadPhoto(fileId);
            if (photo == null) {
                send(chatId, "Не удалось получить фото из Telegram.");
                return;
            }
            photos.accept(updateId, chatId, telegramId, messageId, caption, photo,
                    outcome -> sendKeyboard(chatId, outcome));
        } catch (DataAccessException | TransactionException e) {
            log.warn("Ошибка записи фото-черновика для апдейта {}", updateId, e);
            send(chatId, "Не удалось сохранить черновик. Отправьте фото ещё раз.");
        }
    }

    private void beginRegistration(long chatId) {
        dialogs.put(chatId, new Pending(null, null));
        send(chatId, "Привет! Это бот подтверждения регистрации like-it.\n"
                + "Отправьте логин и код подтверждения с сайта — двумя сообщениями, в любом порядке.");
    }

    private void continueRegistration(long chatId, long telegramId, String text, Map<String, Object> from) {
        Pending p = dialogs.get(chatId);
        if (p == null) {
            send(chatId, "Отправьте /start, чтобы подтвердить регистрацию.");
            return;
        }
        String telegramUsername = String.valueOf(from.getOrDefault("username", ""));

        java.util.regex.Matcher m = CODE_PATTERN.matcher(text.toUpperCase());
        if (m.matches()) {
            String code = m.group(1) + "-" + m.group(2);
            if (p.login() == null) {
                dialogs.put(chatId, new Pending(null, code));
                send(chatId, "Код принял. Теперь отправьте логин, указанный при регистрации.");
            } else {
                dialogs.put(chatId, new Pending(p.login(), code));
                activate(chatId, telegramId, p.login(), code, telegramUsername);
            }
            return;
        }

        // Не похоже на код — считаем логином
        String username = text.toLowerCase();
        if (p.code() == null) {
            dialogs.put(chatId, new Pending(username, null));
            if (!checkLogin(chatId, telegramId, username)) return; // ошибка уже отправлена, логин сохранён
            send(chatId, "Логин принял. Теперь отправьте код подтверждения с сайта.");
        } else {
            dialogs.put(chatId, new Pending(username, p.code()));
            activate(chatId, telegramId, username, p.code(), telegramUsername);
        }
    }

    /** Проверки логина, без которых активация невозможна. false — ошибка уже отправлена. */
    private boolean checkLogin(long chatId, long telegramId, String username) {
        Map<String, Object> user = store.userByUsername(username);
        if (user == null) {
            send(chatId, "Аккаунт с логином «" + username + "» не найден. "
                    + "Зарегистрируйтесь на сайте и отправьте логин ещё раз.");
            return false;
        }
        if (isActive(user)) {
            dialogs.remove(chatId);
            send(chatId, "Аккаунт «" + username + "» уже подтверждён — просто войдите на сайте.");
            return false;
        }
        Long taken = store.userIdByTelegram(telegramId);
        if (taken != null && taken != ((Number) user.get("id")).longValue()) {
            dialogs.remove(chatId);
            send(chatId, "Этот Telegram уже привязан к другому аккаунту.");
            return false;
        }
        return true;
    }

    /** Обе части на месте: сверяем код с сайта, привязываем Telegram и активируем аккаунт. */
    private void activate(long chatId, long telegramId, String username, String code, String telegramUsername) {
        Map<String, Object> user = store.userByUsername(username);
        if (user == null) {
            dialogs.put(chatId, new Pending(null, code));
            send(chatId, "Аккаунт с логином «" + username + "» не найден. Отправьте логин ещё раз.");
            return;
        }
        long userId = ((Number) user.get("id")).longValue();
        if (isActive(user)) {
            dialogs.remove(chatId);
            send(chatId, "Аккаунт «" + username + "» уже подтверждён — просто войдите на сайте.");
            return;
        }
        Long taken = store.userIdByTelegram(telegramId);
        if (taken != null && taken != userId) {
            dialogs.remove(chatId);
            send(chatId, "Этот Telegram уже привязан к другому аккаунту.");
            return;
        }
        String expected = (String) user.get("confirm_code");
        if (expected == null || !expected.equals(code)) {
            dialogs.put(chatId, new Pending(username, null));
            send(chatId, "Код неверный. Отправьте код подтверждения ещё раз — он показан на сайте "
                    + "после регистрации (или через «Потеряли код подтверждения?»).");
            return; // логин сохранён, ждём код
        }
        if (isCodeExpired((String) user.get("confirm_code_expires"))) {
            dialogs.put(chatId, new Pending(username, null));
            send(chatId, "Срок действия кода истёк. Откройте страницу регистрации сайта → "
                    + "«Потеряли код подтверждения?» — там выдадут новый, и отправьте его сюда.");
            return; // логин сохранён, ждём новый код
        }
        store.update("UPDATE users SET telegram_id = ?, telegram_username = ?, is_active = 1, "
                + "confirm_code = NULL, confirm_code_expires = NULL WHERE id = ?",
                telegramId, telegramUsername, userId);
        dialogs.remove(chatId);
        log.info("Аккаунт {} активирован через бота, Telegram привязан", username);
        send(chatId, "✅ Готово! Аккаунт «" + username + "» подтверждён. Возвращайтесь на сайт и входите как обычно.");
    }

    private static boolean isActive(Map<String, Object> user) {
        return ((Number) user.get("is_active")).intValue() == 1;
    }

    /** SQLite-даты вида "2026-12-07 12:00:00" (UTC) — проверка истечения кода. */
    private static boolean isCodeExpired(String expiresAt) {
        if (expiresAt == null || expiresAt.isBlank()) return true;
        try {
            return java.time.Instant.parse(expiresAt.replace(' ', 'T') + "Z").isBefore(java.time.Instant.now());
        } catch (Exception e) {
            return true;
        }
    }

    private void acceptPageLink(long chatId, long telegramId, String url) {
        try {
            publishDraft(chatId, links.acceptText(telegramId, url));
        } catch (ApiException e) {
            send(chatId, e.getMessage());
        }
    }

    private void acceptPhotoLink(long chatId, long telegramId, String url, Object photos) {
        String fileId = largestPhotoId(photos);
        if (fileId == null) {
            send(chatId, "Не удалось прочитать фото.");
            return;
        }
        byte[] photo = downloadPhoto(fileId);
        if (photo == null) {
            send(chatId, "Не удалось получить фото из Telegram.");
            return;
        }
        try {
            publishDraft(chatId, links.acceptPhoto(telegramId, url, photo));
        } catch (ApiException e) {
            send(chatId, e.getMessage());
        }
    }

    private void handlePhotoCallback(long chatId, long telegramId, String chatType, String data,
                                     String callbackId, Map<String, Object> message) {
        if (data.startsWith("f:v:")) {
            long draftId;
            try {
                draftId = Long.parseLong(data.substring(4));
            } catch (NumberFormatException e) {
                if (!callbackId.isBlank()) answerCallback(callbackId, "Кнопка устарела.");
                return;
            }
            if (!callbackId.isBlank()) answerCallback(callbackId, "Распознаю…");
            photos.recognizeLater(draftId, telegramId, outcome -> sendKeyboard(chatId, outcome));
            return;
        }
        PhotoInbox.Outcome outcome;
        try {
            outcome = photos.onCallback(chatType, telegramId, data);
        } catch (DataAccessException | TransactionException e) {
            log.warn("Не удалось обработать кнопку фото-черновика", e);
            if (!callbackId.isBlank()) answerCallback(callbackId, "Не удалось выполнить действие. Нажмите ещё раз.");
            return;
        }
        sendKeyboard(chatId, outcome);
        if (!callbackId.isBlank()) answerCallback(callbackId, outcome.toast());
        clearMarkup(chatId, message, outcome.clearMarkup());
    }

    private void clearMarkup(long chatId, Map<String, Object> message, boolean clear) {
        if (!clear || !(message.get("message_id") instanceof Number messageId)) return;
        call("editMessageReplyMarkup", Map.of(
                "chat_id", chatId,
                "message_id", messageId.intValue(),
                "reply_markup", Map.of("inline_keyboard", List.of())));
    }

    private void sendKeyboard(long chatId, PhotoInbox.Outcome outcome) {
        if (!isConfigured() || outcome == null) return;
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("chat_id", chatId);
        params.put("text", outcome.text());
        params.put("reply_markup", photoMarkup(outcome.keyboard()));
        if (call("sendMessage", params) == null && !outcome.keyboard().isEmpty()) {
            log.warn("Не удалось отправить кнопки фото-черновика; их можно открыть командой /draft");
        }
    }

    private Map<String, Object> photoMarkup(List<List<PhotoInbox.Button>> keyboard) {
        if (keyboard == null || keyboard.isEmpty()) return Map.of("inline_keyboard", List.of());
        List<List<Map<String, String>>> rows = new ArrayList<>();
        for (List<PhotoInbox.Button> row : keyboard) {
            rows.add(row.stream()
                    .map(button -> Map.of("text", button.label(), "callback_data", button.data()))
                    .toList());
        }
        return Map.of("inline_keyboard", rows);
    }

    /** Для тестов: тот же разбор апдейта, что у long polling, без сети. */
    void acceptUpdate(Map<String, Object> update) {
        handleUpdate(update);
    }

    private void publishDraft(long chatId, LinkInbox.Outcome outcome) {
        boolean sent = sendOutcome(chatId, outcome);
        if (!sent && outcome.draftId() != null) {
            links.discardUnsent(outcome.draftId());
            send(chatId, "Не удалось показать превью. Отправьте ссылку ещё раз.");
        }
    }

    private void handleCallback(Map<String, Object> callback) {
        if (callback == null) return;
        Map<String, Object> from = castMap(callback.get("from"));
        Map<String, Object> message = castMap(callback.get("message"));
        if (from == null || message == null) return;
        Map<String, Object> chat = castMap(message.get("chat"));
        if (chat == null || !"private".equals(chat.get("type"))) return;
        long chatId = ((Number) chat.get("id")).longValue();
        long telegramId = ((Number) from.get("id")).longValue();
        String chatType = String.valueOf(chat.getOrDefault("type", ""));
        String data = String.valueOf(callback.getOrDefault("data", ""));
        String callbackId = callback.get("id") instanceof String id ? id : "";
        if (data.startsWith("f:")) {
            handlePhotoCallback(chatId, telegramId, chatType, data, callbackId, message);
            return;
        }
        LinkInbox.Outcome outcome = links.onCallback(chatType, telegramId, data);
        links.deliverAfterCommit(outcome, reply -> {
            if (!sendOutcome(chatId, reply)) throw new IllegalStateException("Telegram не принял ответ");
        });
        if (!callbackId.isBlank()) answerCallback(callbackId, outcome.toast());
        if (message.get("message_id") instanceof Number messageId && outcome.buttons().isEmpty()) {
            call("editMessageReplyMarkup", Map.of(
                    "chat_id", chatId,
                    "message_id", messageId.intValue(),
                    "reply_markup", Map.of("inline_keyboard", List.of())));
        }
    }

    private boolean sendOutcome(long chatId, LinkInbox.Outcome outcome) {
        if (!isConfigured()) return false;
        if (outcome.photo() != null && sendPhoto(chatId, outcome)) return true;
        if (outcome.photo() != null) log.warn("Не удалось отправить фото превью, отправляю текст");
        return sendRich(chatId, outcome) != null;
    }

    private Object sendRich(long chatId, LinkInbox.Outcome outcome) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("chat_id", chatId);
        params.put("text", outcome.text());
        params.put("disable_web_page_preview", true);
        params.put("reply_markup", markup(outcome.buttons()));
        return call("sendMessage", params);
    }

    private boolean sendPhoto(long chatId, LinkInbox.Outcome outcome) {
        long deadline = deadlineAfter(API_TIMEOUT);
        String boundary = "LikeIt" + Long.toHexString(System.nanoTime());
        try {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            String filename = outcome.photoFileName() == null ? "preview.jpg" : outcome.photoFileName();
            writeField(body, boundary, "chat_id", Long.toString(chatId));
            writeField(body, boundary, "caption", caption(outcome.text()));
            writeField(body, boundary, "reply_markup", mapper.writeValueAsString(markup(outcome.buttons())));
            writeFile(body, boundary, filename, outcome.photo());
            body.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(apiUri("sendPhoto"))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                    .build();
            HttpResponse<byte[]> response = sendBefore(request, HttpResponse.BodyHandlers.ofByteArray(), deadline);
            if (response.statusCode() != 200) {
                log.warn("Telegram API sendPhoto: HTTP {}", response.statusCode());
                return false;
            }
            Map<?, ?> parsed = mapper.readValue(response.body(), Map.class);
            return Boolean.TRUE.equals(parsed.get("ok"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            log.warn("Telegram API sendPhoto не отправлен");
            return false;
        }
    }

    byte[] downloadPhoto(String fileId) {
        long deadline = deadlineAfter(photoTimeout);
        Map<String, Object> file = castMap(call("getFile", Map.of("file_id", fileId),
                info -> new BoundedBody(MAX_FILE_INFO_BYTES), deadline));
        if (file == null) return null;
        String path = file.get("file_path") instanceof String value ? value : "";
        if (path.isBlank() || path.contains("..") || path.contains("://") || path.startsWith("/") || path.contains("\\")) {
            log.warn("Telegram вернул неожиданный путь файла");
            return null;
        }
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(apiOrigin.resolve("/file/bot" + botToken + "/" + path))
                    .GET()
                    .build();
            HttpResponse<byte[]> response = sendBefore(request,
                    info -> new BoundedBody(Uploads.MAX_IMAGE_BYTES), deadline);
            return response.statusCode() == 200 ? response.body() : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            log.warn("Не удалось скачать фото Telegram");
            return null;
        }
    }

    private static long deadlineAfter(Duration timeout) {
        return System.nanoTime() + timeout.toNanos();
    }

    private HttpResponse<byte[]> sendBefore(HttpRequest request, HttpResponse.BodyHandler<byte[]> body,
                                            long deadline) throws IOException, InterruptedException {
        if (deadline - System.nanoTime() <= 0) throw new HttpTimeoutException("Истекло время запроса Telegram");
        // Future завершается по окончании BodySubscriber, а не при получении заголовков.
        CompletableFuture<HttpResponse<byte[]>> exchange = http.sendAsync(request, body);
        try {
            HttpResponse<byte[]> response = exchange.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            if (deadline - System.nanoTime() <= 0) throw new TimeoutException();
            return response;
        } catch (TimeoutException e) {
            exchange.cancel(true);
            throw new HttpTimeoutException("Истекло время запроса Telegram");
        } catch (InterruptedException e) {
            exchange.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            throw new IOException("Запрос Telegram завершился ошибкой", e.getCause());
        }
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> body = HttpResponse.BodySubscribers.ofByteArray();
        private int remaining;
        private Flow.Subscription subscription;

        BoundedBody(int limit) {
            remaining = limit;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return body.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            body.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > remaining) {
                    subscription.cancel();
                    body.onError(new IOException("Превышен размер ответа Telegram"));
                    return;
                }
                remaining -= buffer.remaining();
            }
            body.onNext(buffers);
        }

        @Override
        public void onError(Throwable error) {
            body.onError(error);
        }

        @Override
        public void onComplete() {
            body.onComplete();
        }
    }

    private void answerCallback(String callbackId, String toast) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("callback_query_id", callbackId);
        if (toast != null && !toast.isBlank()) params.put("text", toast);
        call("answerCallbackQuery", params);
    }

    private Map<String, Object> markup(List<LinkInbox.Button> buttons) {
        if (buttons == null || buttons.isEmpty()) return Map.of("inline_keyboard", List.of());
        List<Map<String, String>> row = buttons.stream()
                .map(button -> Map.of("text", button.label(), "callback_data", button.data()))
                .toList();
        return Map.of("inline_keyboard", List.of(row));
    }

    private static String caption(String text) {
        if (text.length() <= 1024) return text;
        return text.substring(0, 1023) + "…";
    }

    private static String largestPhotoId(Object raw) {
        if (!(raw instanceof List<?> photos) || photos.isEmpty()) return null;
        Object last = photos.get(photos.size() - 1);
        if (!(last instanceof Map<?, ?> photo)) return null;
        Object id = photo.get("file_id");
        return id instanceof String value && !value.isBlank() ? value : null;
    }

    private static void writeField(ByteArrayOutputStream body, String boundary, String name, String value)
            throws IOException {
        body.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(("Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(value.getBytes(StandardCharsets.UTF_8));
        body.write("\r\n".getBytes(StandardCharsets.UTF_8));
    }

    private static void writeFile(ByteArrayOutputStream body, String boundary, String filename, byte[] bytes)
            throws IOException {
        body.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(("Content-Disposition: form-data; name=\"photo\"; filename=\"" + filename + "\"\r\n")
                .getBytes(StandardCharsets.UTF_8));
        body.write("Content-Type: application/octet-stream\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        body.write(bytes);
        body.write("\r\n".getBytes(StandardCharsets.UTF_8));
    }

    private void send(long chatId, String text) {
        if (!isConfigured()) return;
        call("sendMessage", Map.of("chat_id", chatId, "text", text));
    }

    /** Вызов метода Bot API, возвращает поле result (любого типа) или null при ошибке. */
    private Object call(String method, Map<String, Object> params) {
        return call(method, params, HttpResponse.BodyHandlers.ofByteArray(), deadlineAfter(API_TIMEOUT));
    }

    private URI apiUri(String method) {
        return apiOrigin.resolve("/bot" + botToken + "/" + method);
    }

    private Object call(String method, Map<String, Object> params, HttpResponse.BodyHandler<byte[]> body,
                        long deadline) {
        if (!isConfigured()) return null;
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(apiUri(method))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(params)))
                    .build();
            HttpResponse<byte[]> response = sendBefore(request, body, deadline);
            if (response.statusCode() != 200) {
                log.warn("Telegram API {}: HTTP {}", method, response.statusCode());
                return null;
            }
            Map<String, Object> parsed = mapper.readValue(response.body(), Map.class);
            if (!Boolean.TRUE.equals(parsed.get("ok"))) {
                log.warn("Telegram API {}: ok=false: {}", method, parsed.get("description"));
                return null;
            }
            return parsed.get("result");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            log.warn("Telegram API {}: {}", method, e.getClass().getSimpleName());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castList(Object o) {
        return o instanceof List ? (List<Map<String, Object>>) o : List.of();
    }
}
