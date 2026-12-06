package ru.likeit.telegram;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import ru.likeit.data.Store;

/**
 * Telegram-бот для обязательной привязки аккаунта при регистрации.
 * Long polling вместо webhook — работает за NAT без публичного адреса.
 * Аккаунт создаётся на сайте (неактивным), сайт показывает код подтверждения;
 * в боте: /start → логин → код с сайта — бот связывает telegram_id
 * с аккаунтом и активирует его. Без кода с сайта активация невозможна.
 */
@Component
public class TelegramBot {

    private static final Logger log = LoggerFactory.getLogger(TelegramBot.class);

    private static final String API = "https://api.telegram.org/bot";

    private final Store store;
    private final ObjectMapper mapper;

    /** Диалог привязки по chatId: "" — ждём логин, иначе — ждём код подтверждения для этого логина. */
    private final Map<Long, String> pendingLogins = new ConcurrentHashMap<>();

    private final String botToken;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private volatile String botUsername;

    public TelegramBot(Store store,
                       ObjectMapper mapper,
                       @Value("${app.telegram.bot-token:}") String botToken) {
        this.store = store;
        this.mapper = mapper;
        this.botToken = botToken == null ? "" : botToken.trim();
    }

    public boolean isConfigured() {
        return !botToken.isEmpty();
    }

    /** @username бота (из getMe) — для ссылок t.me/&lt;username&gt; со страницы регистрации. */
    public String botUsername() {
        return botUsername;
    }

    @PostConstruct
    void start() {
        if (!isConfigured()) {
            log.info("TELEGRAM_BOT_TOKEN не задан — привязка Telegram и регистрация недоступны");
            return;
        }
        Map<String, Object> me = castMap(call("getMe", Map.of()));
        if (me == null) {
            log.error("Не удалось подключиться к Telegram (getMe) — бот не запущен");
            return;
        }
        botUsername = (String) me.get("username");
        log.info("Telegram-бот запущен: @{}", botUsername);

        Thread thread = new Thread(this::pollLoop, "telegram-bot");
        thread.setDaemon(true);
        thread.start();
    }

    /** Цикл long polling: getUpdates с ожиданием 25 секунд. */
    private void pollLoop() {
        long offset = 0;
        while (true) {
            try {
                Object result = call("getUpdates",
                        Map.of("offset", offset, "timeout", 25, "allowed_updates", List.of("message")));
                if (result != null) {
                    List<Map<String, Object>> updates = castList(result);
                    for (Map<String, Object> update : updates) {
                        offset = Math.max(offset, ((Number) update.get("update_id")).longValue() + 1);
                        handleMessage(update);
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

    @SuppressWarnings("unchecked")
    private void handleMessage(Map<String, Object> update) {
        Map<String, Object> message = (Map<String, Object>) update.get("message");
        if (message == null) return;
        String text = String.valueOf(message.getOrDefault("text", "")).trim();
        Map<String, Object> chat = (Map<String, Object>) message.get("chat");
        Map<String, Object> from = (Map<String, Object>) message.get("from");
        if (chat == null || from == null) return;

        long chatId = ((Number) chat.get("id")).longValue();
        long telegramId = ((Number) from.get("id")).longValue();

        if (text.startsWith("/cancel")) {
            pendingLogins.remove(chatId);
            send(chatId, "Отменил. Когда будете готовы — отправьте /start заново.");
            return;
        }
        if (text.startsWith("/start")) {
            pendingLogins.put(chatId, "");
            send(chatId, "Привет! Это бот подтверждения регистрации like-it.\n"
                    + "Отправьте логин, указанный при регистрации на сайте.");
            return;
        }

        String pending = pendingLogins.get(chatId);
        if (pending == null) {
            send(chatId, "Отправьте /start, чтобы подтвердить регистрацию.");
            return;
        }
        if (pending.isEmpty()) {
            handleLogin(chatId, telegramId, text.toLowerCase());
        } else {
            handleCode(chatId, telegramId, pending, text.toUpperCase(),
                    String.valueOf(from.getOrDefault("username", "")));
        }
    }

    /** Шаг 1: находим неактивный аккаунт по логину и переходим к вводу кода подтверждения. */
    private void handleLogin(long chatId, long telegramId, String username) {
        Map<String, Object> user = store.userByUsername(username);
        if (user == null) {
            send(chatId, "Аккаунт с логином «" + username + "» не найден. "
                    + "Зарегистрируйтесь на сайте и отправьте логин ещё раз.");
            return; // остаёмся на шаге ввода логина
        }
        if (isActive(user)) {
            pendingLogins.remove(chatId);
            send(chatId, "Аккаунт «" + username + "» уже подтверждён — просто войдите на сайте.");
            return;
        }
        Long taken = store.userIdByTelegram(telegramId);
        if (taken != null && taken != ((Number) user.get("id")).longValue()) {
            pendingLogins.remove(chatId);
            send(chatId, "Этот Telegram уже привязан к другому аккаунту.");
            return;
        }
        pendingLogins.put(chatId, username);
        send(chatId, "Теперь отправьте код подтверждения, который сайт показал вам после регистрации.");
    }

    /** Шаг 2: сверяем код с сайта, привязываем Telegram и активируем аккаунт. */
    private void handleCode(long chatId, long telegramId, String username, String code, String telegramUsername) {
        Map<String, Object> user = store.userByUsername(username);
        if (user == null) {
            pendingLogins.remove(chatId);
            send(chatId, "Аккаунт «" + username + "» не найден. Зарегистрируйтесь на сайте и начните заново: /start");
            return;
        }
        long userId = ((Number) user.get("id")).longValue();
        if (isActive(user)) {
            pendingLogins.remove(chatId);
            send(chatId, "Аккаунт «" + username + "» уже подтверждён — просто войдите на сайте.");
            return;
        }
        Long taken = store.userIdByTelegram(telegramId);
        if (taken != null && taken != userId) {
            pendingLogins.remove(chatId);
            send(chatId, "Этот Telegram уже привязан к другому аккаунту.");
            return;
        }
        String expected = (String) user.get("confirm_code");
        if (expected == null || !expected.equals(code)) {
            send(chatId, "Код неверный. Проверьте и отправьте код подтверждения ещё раз "
                    + "или /cancel, чтобы начать заново.");
            return; // остаёмся на шаге ввода кода
        }
        if (isCodeExpired((String) user.get("confirm_code_expires"))) {
            send(chatId, "Срок действия кода истёк. Откройте страницу регистрации сайта → "
                    + "«Потеряли код подтверждения?» — там выдадут новый.");
            return; // остаёмся на шаге ввода кода
        }
        store.update("UPDATE users SET telegram_id = ?, telegram_username = ?, is_active = 1, "
                + "confirm_code = NULL, confirm_code_expires = NULL WHERE id = ?",
                telegramId, telegramUsername, userId);
        pendingLogins.remove(chatId);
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

    private void send(long chatId, String text) {
        if (!isConfigured()) return;
        call("sendMessage", Map.of("chat_id", chatId, "text", text));
    }

    /** Вызов метода Bot API, возвращает поле result (любого типа) или null при ошибке. */
    private Object call(String method, Map<String, Object> params) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(API + botToken + "/" + method))
                    .timeout(Duration.ofSeconds(35))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(params)))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.warn("Telegram API {}: HTTP {}: {}", method, response.statusCode(), response.body());
                return null;
            }
            Map<String, Object> parsed = mapper.readValue(response.body(), Map.class);
            if (!Boolean.TRUE.equals(parsed.get("ok"))) {
                log.warn("Telegram API {}: ok=false: {}", method, parsed.get("description"));
                return null;
            }
            return parsed.get("result");
        } catch (Exception e) {
            log.warn("Telegram API {}: {}", method, e.getMessage());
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
