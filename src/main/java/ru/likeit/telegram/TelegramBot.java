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
 * в боте: /start → логин и код с сайта в любом порядке — бот связывает telegram_id
 * с аккаунтом и активирует его. Без кода с сайта активация невозможна.
 */
@Component
public class TelegramBot {

    private static final Logger log = LoggerFactory.getLogger(TelegramBot.class);

    private static final String API = "https://api.telegram.org/bot";

    private final Store store;
    private final ObjectMapper mapper;

    /** Диалог привязки по chatId: логин и код подтверждения, вводятся в любом порядке. */
    private record Pending(String login, String code) {}

    private final Map<Long, Pending> dialogs = new ConcurrentHashMap<>();

    /** Код подтверждения: 6 символов из алфавита без похожих знаков, дефис необязателен. */
    private static final java.util.regex.Pattern CODE_PATTERN =
            java.util.regex.Pattern.compile("^([A-Z2-9]{3})-?([A-Z2-9]{3})$");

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
            dialogs.remove(chatId);
            send(chatId, "Отменил. Когда будете готовы — отправьте /start заново.");
            return;
        }
        if (text.startsWith("/start")) {
            dialogs.put(chatId, new Pending(null, null));
            send(chatId, "Привет! Это бот подтверждения регистрации like-it.\n"
                    + "Отправьте логин и код подтверждения с сайта — двумя сообщениями, в любом порядке.");
            return;
        }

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
