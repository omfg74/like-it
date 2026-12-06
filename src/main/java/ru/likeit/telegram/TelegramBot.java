package ru.likeit.telegram;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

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
 * Пользователь жмёт /start &lt;token&gt; в боте, сервер связывает telegram_id
 * с аккаунтом и активирует его. Без валидного токена бот ничего не делает.
 */
@Component
public class TelegramBot {

    private static final Logger log = LoggerFactory.getLogger(TelegramBot.class);

    private static final String API = "https://api.telegram.org/bot";

    private final Store store;
    private final ObjectMapper mapper;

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

    /** @username бота (из getMe) — для ссылок t.me/&lt;username&gt;?start=... */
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
        String text = String.valueOf(message.getOrDefault("text", ""));
        if (!text.startsWith("/start")) return;
        Map<String, Object> chat = (Map<String, Object>) message.get("chat");
        Map<String, Object> from = (Map<String, Object>) message.get("from");
        if (chat == null || from == null) return;

        long chatId = ((Number) chat.get("id")).longValue();
        String[] parts = text.trim().split("\\s+");
        if (parts.length < 2 || parts[1].isBlank()) {
            send(chatId, "Это бот подтверждения регистрации like-it. Перейдите по ссылке со страницы регистрации сайта.");
            return;
        }
        send(chatId, bind(parts[1], from));
    }

    /** Привязка Telegram к аккаунту по одноразовому токену. Возвращает текст ответа. */
    private String bind(String token, Map<String, Object> from) {
        long telegramId = ((Number) from.get("id")).longValue();
        String telegramUsername = String.valueOf(from.getOrDefault("username", ""));

        Map<String, Object> bind = store.bindTokenByValue(token);
        if (bind == null) {
            return "Ссылка недействительна или уже использована. Запросите новую на странице регистрации.";
        }
        String expiresAt = (String) bind.get("expires_at");
        if (isExpired(expiresAt)) {
            store.update("DELETE FROM bind_tokens WHERE token = ?", token);
            return "Срок действия ссылки истёк. Откройте страницу регистрации заново или войдите на сайте под своим логином и паролем — там пришлём новую ссылку.";
        }

        long userId = ((Number) bind.get("user_id")).longValue();
        Map<String, Object> user = store.userById(userId);
        if (user == null) return "Пользователь не найден.";

        Long taken = store.userIdByTelegram(telegramId);
        if (taken != null && taken != userId) {
            return "Этот Telegram уже привязан к другому аккаунту.";
        }

        store.update("UPDATE users SET telegram_id = ?, telegram_username = ?, is_active = 1 WHERE id = ?",
                telegramId, telegramUsername, userId);
        store.update("DELETE FROM bind_tokens WHERE token = ?", token);
        log.info("Аккаунт {} привязан к Telegram @{}", user.get("username"), telegramUsername);
        return "✅ Готово! Аккаунт «" + user.get("username") + "» подтверждён. Возвращайтесь на сайт и входите как обычно.";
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

    /** SQLite-даты вида "2026-12-06 12:00:00" (UTC) — проверка истечения. */
    private static boolean isExpired(String expiresAt) {
        if (expiresAt == null || expiresAt.isBlank()) return false;
        try {
            return Instant.parse(expiresAt.replace(' ', 'T') + "Z").isBefore(Instant.now());
        } catch (Exception e) {
            return false;
        }
    }
}
