package ru.likeit.web;

import java.security.SecureRandom;
import java.time.Duration;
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
import ru.likeit.telegram.TelegramLinks;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    /** Код подтверждения живёт сутки, потом перевыпускается на сайте. */
    private static final Duration CONFIRM_CODE_TTL = Duration.ofDays(1);

    /** Алфавит кода подтверждения без похожих символов (0/O, 1/I/L). */
    private static final String CODE_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";

    private static final SecureRandom RANDOM = new SecureRandom();

    private final Store store;
    private final JwtService jwtService;
    private final PasswordHasher hasher;
    private final TelegramBot telegramBot;
    private final TelegramLinks telegramLinks;

    public AuthController(Store store, JwtService jwtService, PasswordHasher hasher, TelegramBot telegramBot,
                          TelegramLinks telegramLinks) {
        this.store = store;
        this.jwtService = jwtService;
        this.hasher = hasher;
        this.telegramBot = telegramBot;
        this.telegramLinks = telegramLinks;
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
            // Аккаунт создан на сайте, но ещё не подтверждён через бота
            throw new ApiException(403, "Аккаунт ещё не подтверждён — откройте бота, отправьте /start и введите логин и код подтверждения с сайта");
        }
        int tokenVersion = ((Number) user.get("token_version")).intValue();
        String token = jwtService.sign(((Number) user.get("id")).longValue(), (String) user.get("username"), tokenVersion);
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
     * Регистрация на сайте: аккаунт создаётся неактивным, сайт выдаёт код подтверждения.
     * Пользователь вводит в боте логин и этот код — там аккаунт активируется (см. TelegramBot).
     */
    @PostMapping("/register")
    public Map<String, Object> register(@RequestBody Map<String, Object> body) {
        String botUsername = requireTelegramBotUsername();
        String username = str(body.get("username")).trim().toLowerCase();
        String password = str(body.get("password"));
        String displayName = str(body.get("display_name")).trim();
        if (!username.matches("[a-z0-9_.\\-]{2,32}")) {
            throw new ApiException(400, "Логин: 2–32 символа, латиница, цифры, . _ -");
        }
        if (password.length() < 5) {
            throw new ApiException(400, "Пароль минимум 5 символов");
        }
        if (store.userByUsername(username) != null) {
            throw new ApiException(400, "Такой логин уже занят");
        }

        long userId = store.insert(
                "INSERT INTO users (username, display_name, password_hash, role, is_active) VALUES (?, ?, ?, 'user', 0)",
                username, displayName.isEmpty() ? username : displayName, hasher.hash(password));
        String code = newConfirmCode(userId);
        return Map.of(
                "confirm_code", code,
                "bot_username", botUsername);
    }

    /**
     * Перевыпуск кода подтверждения для созданного, но не подтверждённого аккаунта
     * (блок «Потеряли код?» на странице регистрации, требует пароль).
     */
    @PostMapping("/bind-code")
    public Map<String, Object> bindCode(@RequestBody Map<String, Object> body) {
        String botUsername = requireTelegramBotUsername();
        String username = str(body.get("username")).trim().toLowerCase();
        String password = str(body.get("password"));
        Map<String, Object> user = store.userByUsername(username);
        if (user == null || !hasher.verify(password, (String) user.get("password_hash"))) {
            throw new ApiException(401, "Неверный логин или пароль");
        }
        if (((Number) user.get("is_active")).intValue() == 1) {
            throw new ApiException(400, "Аккаунт уже подтверждён — просто войдите");
        }
        return Map.of(
                "confirm_code", newConfirmCode(((Number) user.get("id")).longValue()),
                "bot_username", botUsername);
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

    /** Одноразовая ссылка t.me/бот?start=… для уже вошедшего аккаунта. Роль не меняется. */
    @PostMapping("/telegram-link")
    public Map<String, Object> telegramLink(HttpServletRequest request) {
        String botUsername = requireTelegramBotUsername();
        Map<String, Object> user = AuthInterceptor.currentUser(request);
        long userId = ((Number) user.get("id")).longValue();
        String token = telegramLinks.issue(userId);
        return Map.of(
                "url", "https://t.me/" + botUsername + "?start=" + token,
                "expires_minutes", TelegramLinks.TTL.toMinutes());
    }

    private String requireTelegramBotUsername() {
        String username = telegramBot.botUsername();
        if (username == null) throw new ApiException(503, "Бот Telegram недоступен");
        return username;
    }

    /** Генерирует код подтверждения и сохраняет его за пользователем на сутки. */
    private String newConfirmCode(long userId) {
        StringBuilder sb = new StringBuilder(7);
        for (int i = 0; i < 6; i++) {
            if (i == 3) sb.append('-');
            sb.append(CODE_ALPHABET.charAt(RANDOM.nextInt(CODE_ALPHABET.length())));
        }
        // Прошлогодние коды подчищаем
        store.update("UPDATE users SET confirm_code = NULL, confirm_code_expires = NULL " +
                "WHERE confirm_code IS NOT NULL AND confirm_code_expires < datetime('now')");
        store.update("UPDATE users SET confirm_code = ?, confirm_code_expires = datetime('now', '+1 day') WHERE id = ?",
                sb.toString(), userId);
        return sb.toString();
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
