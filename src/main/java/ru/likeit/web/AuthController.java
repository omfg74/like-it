package ru.likeit.web;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import ru.likeit.data.Store;
import ru.likeit.telegram.TelegramBot;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    /** Одноразовый токен привязки Telegram живёт сутки. */
    private static final Duration BIND_TOKEN_TTL = Duration.ofDays(1);

    private static final SecureRandom RANDOM = new SecureRandom();

    private final Store store;
    private final JwtService jwtService;
    private final PasswordHasher hasher;
    private final TelegramBot telegramBot;

    public AuthController(Store store, JwtService jwtService, PasswordHasher hasher, TelegramBot telegramBot) {
        this.store = store;
        this.jwtService = jwtService;
        this.hasher = hasher;
        this.telegramBot = telegramBot;
    }

    @PostMapping("/login")
    public Map<String, Object> login(@RequestBody Map<String, Object> body, HttpServletResponse response) {
        String username = str(body.get("username")).trim();
        String password = str(body.get("password"));
        if (username.isEmpty() || password.isEmpty()) {
            throw new ApiException(400, "Введите логин и пароль");
        }
        Map<String, Object> user = store.userByUsername(username);
        if (user == null || !hasher.verify(password, (String) user.get("password_hash"))) {
            throw new ApiException(401, "Неверный логин или пароль");
        }
        if (((Number) user.get("is_active")).intValue() == 0) {
            // Аккаунт создан по инвайту, но Telegram ещё не привязан
            throw new ApiException(403, "Аккаунт ещё не подтверждён — завершите привязку Telegram по ссылке из регистрации");
        }
        String token = jwtService.sign(((Number) user.get("id")).longValue(), (String) user.get("username"));
        ResponseCookie cookie = ResponseCookie.from("token", token)
                .httpOnly(true)
                .sameSite("Lax")
                .path("/")
                .maxAge(Duration.ofDays(30))
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        return Map.of("user", store.userDto(user));
    }

    /**
     * Регистрация по инвайт-коду. Аккаунт создаётся неактивным; после привязки
     * Telegram через бота (ссылка bind_url) он активируется.
     */
    @PostMapping("/register")
    public Map<String, Object> register(@RequestBody Map<String, Object> body) {
        if (!telegramBot.isConfigured() || telegramBot.botUsername() == null) {
            throw new ApiException(503, "Регистрация недоступна: бот Telegram не настроен на сервере");
        }
        String username = str(body.get("username")).trim().toLowerCase();
        String password = str(body.get("password"));
        String displayName = str(body.get("display_name")).trim();
        String inviteCode = str(body.get("invite_code")).trim().toUpperCase();
        if (!username.matches("[a-z0-9_.\\-]{2,32}")) {
            throw new ApiException(400, "Логин: 2–32 символа, латиница, цифры, . _ -");
        }
        if (password.length() < 5) {
            throw new ApiException(400, "Пароль минимум 5 символов");
        }
        if (inviteCode.isEmpty()) {
            throw new ApiException(400, "Введите инвайт-код");
        }
        Map<String, Object> invite = store.inviteByCode(inviteCode);
        if (invite == null || invite.get("used_by") != null) {
            throw new ApiException(400, "Инвайт-код недействителен или уже использован");
        }
        if (store.userByUsername(username) != null) {
            throw new ApiException(400, "Такой логин уже занят");
        }

        long userId = store.insert(
                "INSERT INTO users (username, display_name, password_hash, role, is_active) VALUES (?, ?, ?, 'user', 0)",
                username, displayName.isEmpty() ? username : displayName, hasher.hash(password));
        // Атомарно занимаем инвайт; если его успел занять другой — откатываем пользователя
        if (!store.claimInvite(inviteCode, userId)) {
            store.update("DELETE FROM users WHERE id = ?", userId);
            throw new ApiException(400, "Инвайт-код недействителен или уже использован");
        }
        String token = newBindToken(userId);
        return Map.of(
                "bind_url", "https://t.me/" + telegramBot.botUsername() + "?start=" + token,
                "bot_username", telegramBot.botUsername());
    }

    /** Новая ссылка привязки для созданного, но ещё не подтверждённого аккаунта (требует пароль). */
    @PostMapping("/bind-link")
    public Map<String, Object> bindLink(@RequestBody Map<String, Object> body) {
        if (!telegramBot.isConfigured() || telegramBot.botUsername() == null) {
            throw new ApiException(503, "Бот Telegram не настроен на сервере");
        }
        String username = str(body.get("username")).trim();
        String password = str(body.get("password"));
        Map<String, Object> user = store.userByUsername(username);
        if (user == null || !hasher.verify(password, (String) user.get("password_hash"))) {
            throw new ApiException(401, "Неверный логин или пароль");
        }
        if (((Number) user.get("is_active")).intValue() == 1) {
            throw new ApiException(400, "Аккаунт уже подтверждён — просто войдите");
        }
        String token = newBindToken(((Number) user.get("id")).longValue());
        return Map.of(
                "bind_url", "https://t.me/" + telegramBot.botUsername() + "?start=" + token,
                "bot_username", telegramBot.botUsername());
    }

    /** Статус подтверждения аккаунта для страницы регистрации (требует логин и пароль). */
    @PostMapping("/bind-status")
    public Map<String, Object> bindStatus(@RequestBody Map<String, Object> body) {
        String username = str(body.get("username")).trim();
        String password = str(body.get("password"));
        Map<String, Object> user = store.userByUsername(username);
        if (user == null || !hasher.verify(password, (String) user.get("password_hash"))) {
            throw new ApiException(401, "Неверный логин или пароль");
        }
        return Map.of("confirmed", ((Number) user.get("is_active")).intValue() == 1);
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(HttpServletResponse response) {
        ResponseCookie cookie = ResponseCookie.from("token", "")
                .httpOnly(true)
                .sameSite("Lax")
                .path("/")
                .maxAge(0)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        return Map.of("ok", true);
    }

    @GetMapping("/me")
    public Map<String, Object> me(HttpServletRequest request) {
        Map<String, Object> user = AuthInterceptor.currentUser(request);
        return Map.of("user", store.userDto(user));
    }

    /** Одноразовый токен привязки: /start &lt;token&gt; в боте активирует аккаунт. */
    private String newBindToken(long userId) {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        String token = HexFormat.of().formatHex(bytes);
        // Протухшие токены подчищаем; старые живые не трогаем — чтобы не сломать уже выданную ссылку
        store.update("DELETE FROM bind_tokens WHERE expires_at < datetime('now')");
        store.update("INSERT INTO bind_tokens (token, user_id, expires_at) VALUES (?, ?, datetime('now', '+1 day'))",
                token, userId);
        return token;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
