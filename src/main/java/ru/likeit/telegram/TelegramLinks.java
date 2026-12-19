package ru.likeit.telegram;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import ru.likeit.data.Store;
import ru.likeit.data.Store.LinkToken;
import ru.likeit.web.ApiException;

/**
 * Одноразовая ссылка /start для уже существующего аккаунта.
 * Роль и активность не меняются, чужая и повторная привязка не проходят.
 */
@Service
public class TelegramLinks {

    public static final Duration TTL = Duration.ofMinutes(15);

    private static final SecureRandom RANDOM = new SecureRandom();

    private final Store store;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public TelegramLinks(Store store, PlatformTransactionManager transactions, Clock clock) {
        this.store = store;
        this.transactions = new TransactionTemplate(transactions);
        this.clock = clock;
    }

    public String issue(long userId) {
        String token = randomToken();
        transactions.executeWithoutResult(status -> {
            var user = store.activeUserById(userId);
            if (user == null) throw new ApiException(401, "Требуется вход");
            if (user.get("telegram_id") != null) {
                throw new ApiException(409, "Telegram уже привязан");
            }
            store.deleteUnusedLinkTokens(userId);
            store.insertLinkToken(token, userId, clock.millis() + TTL.toMillis());
        });
        return token;
    }

    public String consume(String token, long telegramId, String telegramUsername) {
        String result = transactions.execute(status -> consumeLocked(status, token, telegramId, telegramUsername));
        if (result == null) throw new IllegalStateException("Привязка Telegram не вернула результат");
        return result;
    }

    private String consumeLocked(TransactionStatus status, String token, long telegramId, String telegramUsername) {
        LinkToken row = store.linkToken(token);
        if (row == null) return "Ссылка недействительна.";
        long now = clock.millis();
        if (row.usedAt() != null) return "Эта ссылка уже использована. Получите новую на сайте.";
        if (row.expiresAt() <= now) return "Ссылка устарела. На сайте нажмите «Привязать Telegram» ещё раз.";
        var user = store.activeUserById(row.userId());
        if (user == null) return "Аккаунт неактивен. Telegram не привязан.";
        if (user.get("telegram_id") != null) {
            return "К этому аккаунту уже привязан Telegram. Новую привязку не делаю.";
        }
        Long taken = store.userIdByTelegram(telegramId);
        if (taken != null && taken != row.userId()) {
            return "Этот Telegram уже привязан к другому аккаунту.";
        }
        if (store.markLinkTokenUsed(token, now, now) != 1) {
            return "Эта ссылка уже использована. Получите новую на сайте.";
        }
        try {
            int linked = store.linkTelegram(row.userId(), telegramId, telegramUsername);
            if (linked != 1) {
                status.setRollbackOnly();
                return "К этому аккаунту уже привязан Telegram. Новую привязку не делаю.";
            }
        } catch (DataIntegrityViolationException e) {
            status.setRollbackOnly();
            return "Этот Telegram уже привязан к другому аккаунту.";
        }
        return "Telegram привязан к аккаунту «" + user.get("username") + "». Можно отправить фото.";
    }

    private static String randomToken() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        StringBuilder token = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) token.append("%02x".formatted(b));
        return token.toString();
    }
}
