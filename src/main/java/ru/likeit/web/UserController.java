package ru.likeit.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import ru.likeit.data.Store;

/** Пользователи, подписки, лента публичных карточек и раздел want-it. */
@RestController
public class UserController {

    private final Store store;

    public UserController(Store store) {
        this.store = store;
    }

    private static final int PAGE_SIZE = 50;

    /** Список активных пользователей для поиска людей и подписок, порциями по PAGE_SIZE. */
    @GetMapping("/api/users")
    public Map<String, Object> list(HttpServletRequest request,
                                    @RequestParam(required = false, defaultValue = "") String q,
                                    @RequestParam(required = false, defaultValue = "0") int offset) {
        Map<String, Object> me = AuthInterceptor.currentUser(request);
        long myId = ((Number) me.get("id")).longValue();
        String like = "%" + q.trim() + "%";
        // Запрашиваем на одну запись больше, чтобы понять, есть ли следующая страница
        List<Map<String, Object>> rows = store.queryForList("""
                SELECT id, username, display_name FROM users
                WHERE is_active = 1 AND id != ? AND (username LIKE ? OR display_name LIKE ?)
                ORDER BY username LIMIT ? OFFSET ?
                """, List.of(myId, like, like, PAGE_SIZE + 1, Math.max(0, offset)));
        boolean hasMore = rows.size() > PAGE_SIZE;
        if (hasMore) rows = rows.subList(0, PAGE_SIZE);
        List<Map<String, Object>> users = rows.stream()
                .map(u -> withFollowing(me, u))
                .toList();
        return Map.of("users", users, "has_more", hasMore);
    }

    /** Публичный профиль: данные, счётчики и публичные карточки. */
    @GetMapping("/api/users/{username}")
    public Map<String, Object> profile(HttpServletRequest request, @PathVariable String username) {
        Map<String, Object> u = store.firstPublicUserByUsername(username);
        if (u == null) throw new ApiException(404, "Пользователь не найден");
        long userId = ((Number) u.get("id")).longValue();
        Map<String, Object> me = AuthInterceptor.currentUser(request);

        List<Map<String, Object>> items = store.queryForList("""
                SELECT * FROM items WHERE user_id = ? AND is_public = 1
                ORDER BY datetime(created_at) DESC, id DESC LIMIT 500
                """, List.of(userId)).stream()
                .map(i -> store.itemDto(i, false, me == null ? null : ((Number) me.get("id")).longValue()))
                .toList();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", u.get("id"));
        out.put("username", u.get("username"));
        out.put("display_name", u.get("display_name"));
        out.put("created_at", u.get("created_at"));
        out.put("followers", store.countFollowers(userId));
        out.put("following", store.countFollowing(userId));
        out.put("is_following", me != null && store.isFollowing(((Number) me.get("id")).longValue(), userId));

        return Map.of("user", out, "items", items);
    }

    @PostMapping("/api/users/{id}/follow")
    public Map<String, Object> follow(HttpServletRequest request, @PathVariable long id) {
        Map<String, Object> me = AuthInterceptor.currentUser(request);
        long myId = ((Number) me.get("id")).longValue();
        Map<String, Object> target = store.activeUserById(id);
        if (target == null) throw new ApiException(404, "Пользователь не найден");
        if (myId == id) throw new ApiException(400, "Нельзя подписаться на себя");
        store.update("INSERT OR IGNORE INTO follows (follower_id, followee_id) VALUES (?, ?)", myId, id);
        return Map.of("ok", true);
    }

    @PostMapping("/api/users/{id}/unfollow")
    public Map<String, Object> unfollow(HttpServletRequest request, @PathVariable long id) {
        Map<String, Object> me = AuthInterceptor.currentUser(request);
        long myId = ((Number) me.get("id")).longValue();
        store.update("DELETE FROM follows WHERE follower_id = ? AND followee_id = ?", myId, id);
        return Map.of("ok", true);
    }

    /** Теги текущего пользователя с количеством карточек. */
    @GetMapping("/api/my-tags")
    public Map<String, Object> myTags(HttpServletRequest request) {
        Map<String, Object> me = AuthInterceptor.currentUser(request);
        long myId = ((Number) me.get("id")).longValue();
        return Map.of("tags", store.myTags(myId));
    }

    /** Лента: публичные карточки тех, на кого подписан. */
    @GetMapping("/api/feed")
    public Map<String, Object> feed(HttpServletRequest request) {
        Map<String, Object> me = AuthInterceptor.currentUser(request);
        long myId = ((Number) me.get("id")).longValue();
        List<Map<String, Object>> items = store.queryForList("""
                SELECT i.* FROM items i
                JOIN follows f ON f.followee_id = i.user_id AND f.follower_id = ?
                WHERE i.is_public = 1
                ORDER BY datetime(i.created_at) DESC, i.id DESC
                LIMIT 200
                """, List.of(myId)).stream()
                .map(i -> store.itemDto(i, true, myId))
                .toList();
        return Map.of("items", items);
    }

    /** Раздел want-it: публичные карточки других пользователей, отмеченные мной. */
    @GetMapping("/api/wants")
    public Map<String, Object> wants(HttpServletRequest request) {
        Map<String, Object> me = AuthInterceptor.currentUser(request);
        long myId = ((Number) me.get("id")).longValue();
        List<Map<String, Object>> items = store.queryForList("""
                SELECT i.* FROM items i
                JOIN wants w ON w.item_id = i.id AND w.user_id = ?
                WHERE i.is_public = 1
                ORDER BY datetime(w.created_at) DESC, i.id DESC
                LIMIT 500
                """, List.of(myId)).stream()
                .map(i -> store.itemDto(i, true, myId))
                .toList();
        return Map.of("items", items);
    }

    private Map<String, Object> withFollowing(Map<String, Object> me, Map<String, Object> u) {
        Map<String, Object> out = new LinkedHashMap<>(u);
        long myId = ((Number) me.get("id")).longValue();
        out.put("is_following", store.isFollowing(myId, ((Number) u.get("id")).longValue()));
        return out;
    }
}
