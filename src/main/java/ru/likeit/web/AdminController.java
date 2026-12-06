package ru.likeit.web;

import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import ru.likeit.data.Store;
import ru.likeit.data.Uploads;

/** Админка: управление пользователями и инвайт-кодами регистрации. */
@RestController
public class AdminController {

    /** Алфавит инвайт-кодов без похожих символов (0/O, 1/I/l). */
    private static final String CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private static final SecureRandom RANDOM = new SecureRandom();

    private final Store store;
    private final Uploads uploads;
    private final PasswordHasher hasher;

    public AdminController(Store store, Uploads uploads, PasswordHasher hasher) {
        this.store = store;
        this.uploads = uploads;
        this.hasher = hasher;
    }

    @GetMapping("/api/admin/users")
    public Map<String, Object> list() {
        List<Map<String, Object>> users = store.queryForList("""
                SELECT u.id, u.username, u.display_name, u.role, u.is_active, u.telegram_username, u.created_at,
                       (SELECT COUNT(*) FROM items i WHERE i.user_id = u.id) AS items_count
                FROM users u ORDER BY u.id
                """, List.of()).stream()
                .map(AdminController::adminUserDto)
                .toList();
        return Map.of("users", users);
    }

    @PostMapping("/api/admin/users")
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        String username = str(body.get("username")).trim().toLowerCase();
        String password = str(body.get("password"));
        if (!username.matches("[a-z0-9_.\\-]{2,32}")) {
            throw new ApiException(400, "Логин: 2–32 символа, латиница, цифры, . _ -");
        }
        if (password.length() < 5) {
            throw new ApiException(400, "Пароль минимум 5 символов");
        }
        if (store.userByUsername(username) != null) {
            throw new ApiException(400, "Такой логин уже занят");
        }
        String role = "admin".equals(body.get("role")) ? "admin" : "user";
        String displayName = str(body.get("display_name")).trim();
        long id = store.insert(
                "INSERT INTO users (username, display_name, password_hash, role) VALUES (?, ?, ?, ?)",
                username, displayName.isEmpty() ? username : displayName, hasher.hash(password), role);
        return Map.of("user", store.userDto(store.userById(id)));
    }

    @PutMapping("/api/admin/users/{id}")
    public Map<String, Object> update(HttpServletRequest request, @PathVariable long id, @RequestBody Map<String, Object> body) {
        Map<String, Object> target = store.userById(id);
        if (target == null) throw new ApiException(404, "Пользователь не найден");
        Map<String, Object> me = AuthInterceptor.currentUser(request);
        long myId = ((Number) me.get("id")).longValue();

        String role = body.containsKey("role")
                ? ("admin".equals(body.get("role")) ? "admin" : "user")
                : (String) target.get("role");
        boolean active = body.containsKey("is_active")
                ? Boolean.TRUE.equals(body.get("is_active"))
                : ((Number) target.get("is_active")).intValue() == 1;

        if (myId == id && (!"admin".equals(role) || !active)) {
            throw new ApiException(400, "Нельзя лишить себя прав админа или деактивировать себя");
        }

        String password = str(body.get("password"));
        if (!password.isEmpty() && password.length() < 5) {
            throw new ApiException(400, "Пароль минимум 5 символов");
        }
        String displayName = body.containsKey("display_name")
                ? str(body.get("display_name")).trim()
                : (String) target.get("display_name");

        store.update("UPDATE users SET display_name = ?, role = ?, is_active = ? WHERE id = ?",
                displayName, role, active ? 1 : 0, id);
        if (!password.isEmpty()) {
            store.update("UPDATE users SET password_hash = ? WHERE id = ?", hasher.hash(password), id);
        }
        return Map.of("user", store.userDto(store.userById(id)));
    }

    @DeleteMapping("/api/admin/users/{id}")
    public Map<String, Object> delete(HttpServletRequest request, @PathVariable long id) {
        Map<String, Object> target = store.userById(id);
        if (target == null) throw new ApiException(404, "Пользователь не найден");
        Map<String, Object> me = AuthInterceptor.currentUser(request);
        long myId = ((Number) me.get("id")).longValue();
        if (myId == id) throw new ApiException(400, "Нельзя удалить себя");

        // Файлы карточек пользователя удаляем вручную, записи уберёт ON DELETE CASCADE
        List<Long> itemIds = store.queryForList("SELECT id FROM items WHERE user_id = ?", List.of(id)).stream()
                .map(i -> ((Number) i.get("id")).longValue())
                .toList();
        for (long itemId : itemIds) {
            uploads.deleteFiles(store.itemPhotoFilenames(itemId));
        }
        store.update("DELETE FROM users WHERE id = ?", id);
        return Map.of("ok", true);
    }

    // --- Инвайт-коды регистрации ---

    @GetMapping("/api/admin/invites")
    public Map<String, Object> invites() {
        List<Map<String, Object>> invites = store.queryForList("""
                SELECT i.code, i.created_at, i.used_at, u.username AS used_by_username
                FROM invites i LEFT JOIN users u ON u.id = i.used_by
                ORDER BY i.created_at DESC, i.code
                """, List.of()).stream()
                .map(AdminController::inviteDto)
                .toList();
        return Map.of("invites", invites);
    }

    @PostMapping("/api/admin/invites")
    public Map<String, Object> createInvite(HttpServletRequest request) {
        Map<String, Object> me = AuthInterceptor.currentUser(request);
        long createdBy = ((Number) me.get("id")).longValue();
        String code;
        do {
            code = randomCode();
        } while (store.inviteByCode(code) != null);
        store.update("INSERT INTO invites (code, created_by) VALUES (?, ?)", code, createdBy);
        return Map.of("code", code);
    }

    @DeleteMapping("/api/admin/invites/{code}")
    public Map<String, Object> revokeInvite(@PathVariable String code) {
        Map<String, Object> invite = store.inviteByCode(code);
        if (invite == null) throw new ApiException(404, "Инвайт не найден");
        if (invite.get("used_by") != null) throw new ApiException(400, "Использованный инвайт нельзя удалить");
        store.update("DELETE FROM invites WHERE code = ?", code);
        return Map.of("ok", true);
    }

    private static String randomCode() {
        StringBuilder sb = new StringBuilder(9);
        for (int i = 0; i < 8; i++) {
            if (i == 4) sb.append('-');
            sb.append(CODE_ALPHABET.charAt(RANDOM.nextInt(CODE_ALPHABET.length())));
        }
        return sb.toString();
    }

    private static Map<String, Object> inviteDto(Map<String, Object> i) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", i.get("code"));
        out.put("created_at", i.get("created_at"));
        out.put("used_at", i.get("used_at"));
        out.put("used_by_username", i.get("used_by_username"));
        out.put("used", i.get("used_by_username") != null);
        return out;
    }

    private static Map<String, Object> adminUserDto(Map<String, Object> u) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", u.get("id"));
        out.put("username", u.get("username"));
        out.put("display_name", u.get("display_name"));
        out.put("role", u.get("role"));
        out.put("is_active", ((Number) u.get("is_active")).intValue() == 1);
        out.put("telegram_username", u.get("telegram_username"));
        out.put("created_at", u.get("created_at"));
        out.put("items_count", u.get("items_count"));
        return out;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
