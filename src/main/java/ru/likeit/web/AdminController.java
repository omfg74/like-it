package ru.likeit.web;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import ru.likeit.data.Store;
import ru.likeit.data.Uploads;

/** Админка: управление пользователями. */
@RestController
public class AdminController {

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

    @GetMapping("/api/admin/pending")
    public Map<String, Object> pending() {
        List<Map<String, Object>> users = store.queryForList("""
                SELECT id, username, display_name, created_at
                FROM users WHERE is_active = 0
                ORDER BY created_at DESC, id DESC
                """, List.of());
        return Map.of("count", users.size(), "users", users);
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
            store.update(
                    "UPDATE users SET password_hash = ?, token_version = token_version + 1 WHERE id = ?",
                    hasher.hash(password), id);
        }
        return Map.of("user", store.userDto(store.userById(id)));
    }

    @DeleteMapping("/api/admin/users/{id}")
    @Transactional
    public Map<String, Object> delete(HttpServletRequest request, @PathVariable long id) {
        Map<String, Object> target = store.userById(id);
        if (target == null) throw new ApiException(404, "Пользователь не найден");
        Map<String, Object> me = AuthInterceptor.currentUser(request);
        long myId = ((Number) me.get("id")).longValue();
        if (myId == id) throw new ApiException(400, "Нельзя удалить себя");

        List<String> filenames = store.queryForList("""
                SELECT p.filename FROM photos p JOIN items i ON i.id = p.item_id WHERE i.user_id = ?
                UNION
                SELECT filename FROM photo_drafts WHERE user_id = ? AND filename <> ''
                """, List.of(id, id)).stream()
                .map(row -> (String) row.get("filename"))
                .toList();
        store.update("DELETE FROM users WHERE id = ?", id);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                uploads.deleteFiles(filenames);
            }
        });
        return Map.of("ok", true);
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
