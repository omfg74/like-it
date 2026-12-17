package ru.likeit.data;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Component;

import ru.likeit.web.HttpLinks;
import ru.likeit.web.PasswordHasher;

/** Доступ к данным: пользователи, карточки, фото, подписки, want-it. */
@Component
public class Store {

    private static final Logger log = LoggerFactory.getLogger(Store.class);

    private final JdbcTemplate jdbc;

    public Store(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @jakarta.annotation.PostConstruct
    void init() {
        // WAL переживёт несколько процессов чтения и снизит блокировки записи
        jdbc.execute("PRAGMA journal_mode = WAL");
        migrateUsersTable();
    }

    /** Для баз, созданных до появления Telegram: добавляем колонки, если их нет. */
    private void migrateUsersTable() {
        List<String> columns = jdbc.queryForList("PRAGMA table_info(users)").stream()
                .map(c -> (String) c.get("name"))
                .toList();
        if (!columns.contains("telegram_id")) {
            jdbc.execute("ALTER TABLE users ADD COLUMN telegram_id INTEGER");
            log.info("Добавлена колонка users.telegram_id");
        }
        if (!columns.contains("telegram_username")) {
            jdbc.execute("ALTER TABLE users ADD COLUMN telegram_username TEXT NOT NULL DEFAULT ''");
            log.info("Добавлена колонка users.telegram_username");
        }
        if (!columns.contains("confirm_code")) {
            jdbc.execute("ALTER TABLE users ADD COLUMN confirm_code TEXT");
            log.info("Добавлена колонка users.confirm_code");
        }
        if (!columns.contains("confirm_code_expires")) {
            jdbc.execute("ALTER TABLE users ADD COLUMN confirm_code_expires TEXT");
            log.info("Добавлена колонка users.confirm_code_expires");
        }
        if (!columns.contains("token_version")) {
            jdbc.execute("ALTER TABLE users ADD COLUMN token_version INTEGER NOT NULL DEFAULT 0");
            log.info("Добавлена колонка users.token_version");
        }
        ensureVisionSettings();
    }

    /** Одна строка настроек. CREATE TABLE в schema.sql покрывает и уже существующие базы. */
    private void ensureVisionSettings() {
        jdbc.update("""
                INSERT INTO vision_settings (id, enabled, base_url, model)
                VALUES (1, 0, '', '')
                ON CONFLICT(id) DO NOTHING
                """);
    }

    public void seedAdminIfEmpty(PasswordHasher hasher) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM users", Long.class);
        if (count != null && count == 0) {
            jdbc.update("INSERT INTO users (username, display_name, password_hash, role) VALUES (?, ?, ?, ?)",
                    "admin", "Администратор", hasher.hash("admin123"), "admin");
            log.info("Создан администратор по умолчанию: admin / admin123 — смените пароль!");
        }
    }

    // --- Поиск одной записи ---
    public Map<String, Object> userById(long id) {
        return first(jdbc.queryForList("SELECT * FROM users WHERE id = ?", id));
    }

    public Map<String, Object> userByUsername(String username) {
        return first(jdbc.queryForList("SELECT * FROM users WHERE username = ?", username));
    }

    public Map<String, Object> itemById(long id) {
        return first(jdbc.queryForList("SELECT * FROM items WHERE id = ?", id));
    }

    private static Map<String, Object> first(List<Map<String, Object>> rows) {
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** SELECT-запрос со списком параметров. */
    public List<Map<String, Object>> queryForList(String sql, List<Object> params) {
        return jdbc.queryForList(sql, params.toArray());
    }

    /** UPDATE/DELETE/INSERT без возврата id. */
    public int update(String sql, Object... args) {
        return jdbc.update(sql, args);
    }

    public Map<String, Object> photoById(long photoId, long itemId) {
        return first(jdbc.queryForList("SELECT * FROM photos WHERE id = ? AND item_id = ?", photoId, itemId));
    }

    public Map<String, Object> activeUserById(long id) {
        Map<String, Object> u = userById(id);
        if (u == null || ((Number) u.get("is_active")).intValue() == 0) return null;
        return u;
    }

    public Map<String, Object> firstPublicUserByUsername(String username) {
        return first(jdbc.queryForList(
                "SELECT id, username, display_name, created_at FROM users WHERE username = ? AND is_active = 1",
                username));
    }

    // --- Регистрация: подтверждение через Telegram-бота ---

    /** Активный пользователь с этой привязкой Telegram или null. */
    public Map<String, Object> activeUserByTelegram(long telegramId) {
        Long id = userIdByTelegram(telegramId);
        if (id == null) return null;
        return activeUserById(id);
    }

    /** id пользователя, к которому уже привязан этот Telegram, или null. */
    public Long userIdByTelegram(long telegramId) {
        Map<String, Object> row = first(jdbc.queryForList(
                "SELECT id FROM users WHERE telegram_id = ?", telegramId));
        return row == null ? null : ((Number) row.get("id")).longValue();
    }

    public long countFollowers(long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM follows WHERE followee_id = ?", Long.class, userId);
    }

    public long countFollowing(long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM follows WHERE follower_id = ?", Long.class, userId);
    }

    public boolean isFollowing(long followerId, long followeeId) {
        return !jdbc.queryForList(
                "SELECT 1 FROM follows WHERE follower_id = ? AND followee_id = ?", followerId, followeeId).isEmpty();
    }

    public long createItem(long userId, String title, String comment, String link,
                           String place, Double lat, Double lng, int isPublic) {
        return insert("""
                INSERT INTO items (user_id, title, comment, link, place, lat, lng, is_public)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, userId, title, comment, link, place, lat, lng, isPublic);
    }

    /** INSERT с возвратом сгенерированного id. */
    public long insert(String sql, Object... args) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) throw new IllegalStateException("База не вернула id вставленной записи");
        return key.longValue();
    }

    // --- Want-it (лайки чужих карточек) ---
    public long wantsCount(long itemId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM wants WHERE item_id = ?", Long.class, itemId);
    }

    public boolean isWanted(long userId, long itemId) {
        return !jdbc.queryForList(
                "SELECT 1 FROM wants WHERE user_id = ? AND item_id = ?", userId, itemId).isEmpty();
    }

    // --- DTO для JSON-ответов ---
    public Map<String, Object> userDto(Map<String, Object> u) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", u.get("id"));
        out.put("username", u.get("username"));
        out.put("display_name", u.get("display_name"));
        out.put("role", u.get("role"));
        out.put("telegram_username", u.get("telegram_username"));
        return out;
    }

    public int photoCount(long itemId) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM photos WHERE item_id = ?", Long.class, itemId);
        if (count == null) throw new IllegalStateException("База не вернула число фото");
        return Math.toIntExact(count);
    }

    public List<Map<String, Object>> photosDto(long itemId) {
        return jdbc.queryForList("SELECT id, filename FROM photos WHERE item_id = ? ORDER BY id", itemId).stream()
                .map(p -> Map.<String, Object>of("id", p.get("id"), "url", "/uploads/" + p.get("filename")))
                .toList();
    }

    public Map<String, Object> itemDto(Map<String, Object> item, boolean withAuthor) {
        return itemDto(item, withAuthor, null);
    }

    /** DTO карточки; viewerId — кто смотрит, для флага want-it (null — аноним). */
    public Map<String, Object> itemDto(Map<String, Object> item, boolean withAuthor, Long viewerId) {
        Map<String, Object> out = new LinkedHashMap<>();
        long id = ((Number) item.get("id")).longValue();
        out.put("id", id);
        out.put("user_id", item.get("user_id"));
        out.put("title", item.get("title"));
        out.put("tags", tagNamesFor(id));
        out.put("comment", item.get("comment"));
        out.put("link", HttpLinks.publicUrl(item.get("link") == null ? "" : String.valueOf(item.get("link"))));
        out.put("place", item.get("place"));
        out.put("lat", item.get("lat"));
        out.put("lng", item.get("lng"));
        out.put("is_public", ((Number) item.get("is_public")).intValue() != 0);
        out.put("created_at", item.get("created_at"));
        out.put("updated_at", item.get("updated_at"));
        out.put("photos", photosDto(id));
        out.put("wants", wantsCount(id));
        out.put("wanted_by_me", viewerId != null && isWanted(viewerId, id));
        if (withAuthor) {
            Map<String, Object> author = userById(((Number) item.get("user_id")).longValue());
            out.put("author", author == null ? null : userDto(author));
        }
        return out;
    }

    public List<String> itemPhotoFilenames(long itemId) {
        return jdbc.queryForList("SELECT filename FROM photos WHERE item_id = ?", itemId).stream()
                .map(p -> (String) p.get("filename"))
                .toList();
    }

    // --- Теги ---
    public List<String> tagNamesFor(long itemId) {
        return jdbc.queryForList("""
                SELECT t.name FROM item_tags it
                JOIN tags t ON t.id = it.tag_id
                WHERE it.item_id = ?
                ORDER BY t.name
                """, itemId).stream()
                .map(p -> (String) p.get("name"))
                .toList();
    }

    /** id тега по имени, при отсутствии — создаёт. */
    public long tagIdByName(String name) {
        Map<String, Object> existing = first(jdbc.queryForList("SELECT id FROM tags WHERE name = ?", name));
        if (existing != null) return ((Number) existing.get("id")).longValue();
        return insert("INSERT INTO tags (name) VALUES (?)", name);
    }

    public void attachTag(long itemId, long tagId) {
        jdbc.update("INSERT OR IGNORE INTO item_tags (item_id, tag_id) VALUES (?, ?)", itemId, tagId);
    }

    public void detachAllTags(long itemId) {
        jdbc.update("DELETE FROM item_tags WHERE item_id = ?", itemId);
    }

    public Map<String, Object> visionSettings() {
        Map<String, Object> row = first(jdbc.queryForList(
                "SELECT enabled, base_url, model FROM vision_settings WHERE id = 1"));
        if (row == null) throw new IllegalStateException("В базе нет настроек распознавания");
        return row;
    }

    public void saveVisionSettings(boolean enabled, String baseUrl, String model) {
        int updated = jdbc.update(
                "UPDATE vision_settings SET enabled = ?, base_url = ?, model = ? WHERE id = 1",
                enabled ? 1 : 0, baseUrl, model);
        if (updated != 1) throw new IllegalStateException("Не удалось сохранить настройки распознавания");
    }

    /** Теги пользователя с количеством карточек — для чипсов и подсказок. */
    public List<Map<String, Object>> myTags(long userId) {
        return jdbc.queryForList("""
                SELECT t.name AS name, COUNT(*) AS cnt
                FROM item_tags it
                JOIN tags t ON t.id = it.tag_id
                JOIN items i ON i.id = it.item_id
                WHERE i.user_id = ?
                GROUP BY t.name
                ORDER BY cnt DESC, t.name
                LIMIT 100
                """, userId);
    }

    // --- Черновики импорта ссылки из Telegram ---

    /** Черновик ссылки. image == null, если фото нет. itemId == null, пока карточка не создана. */
    public record LinkDraft(
            long id,
            long telegramId,
            long userId,
            String sourceUrl,
            String title,
            String comment,
            byte[] image,
            String imageExt,
            long createdAt,
            long expiresAt,
            String status,
            Long itemId) {
    }

    private static final String INSERT_LINK_DRAFT = """
            INSERT INTO link_drafts
                (telegram_id, user_id, source_url, title, comment, image, image_ext, created_at, expires_at, status)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'open')
            """;

    private static final String SELECT_LINK_DRAFT = """
            SELECT id, telegram_id, user_id, source_url, title, comment, image, image_ext,
                   created_at, expires_at, status, item_id
            FROM link_drafts
            WHERE id = ?
            """;

    public long insertLinkDraft(long telegramId, long userId, String sourceUrl, String title, String comment,
                                byte[] image, String imageExt, long createdAt, long expiresAt) {
        return insert(INSERT_LINK_DRAFT, telegramId, userId, sourceUrl, title, comment, image, imageExt,
                createdAt, expiresAt);
    }

    public LinkDraft linkDraft(long id) {
        List<LinkDraft> rows = jdbc.query(SELECT_LINK_DRAFT, (rs, row) -> new LinkDraft(
                rs.getLong("id"),
                rs.getLong("telegram_id"),
                rs.getLong("user_id"),
                rs.getString("source_url"),
                rs.getString("title"),
                rs.getString("comment"),
                rs.getBytes("image"),
                rs.getString("image_ext"),
                rs.getLong("created_at"),
                rs.getLong("expires_at"),
                rs.getString("status"),
                rs.getObject("item_id") == null ? null : rs.getLong("item_id")), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public int markLinkDraftSaved(long id, long itemId) {
        return jdbc.update(
                "UPDATE link_drafts SET status = 'saved', item_id = ? WHERE id = ? AND status = 'open'",
                itemId, id);
    }

    public int markLinkDraftCancelled(long id) {
        return jdbc.update(
                "UPDATE link_drafts SET status = 'cancelled' WHERE id = ? AND status = 'open'", id);
    }

    public int deleteOpenLinkDraft(long id) {
        return jdbc.update("DELETE FROM link_drafts WHERE id = ? AND status = 'open' AND item_id IS NULL", id);
    }

    /** Удаляет уже закрытые черновики старше указанного момента. Открытые не трогает. */
    public void purgeFinishedLinkDrafts(long createdBeforeMillis) {
        jdbc.update(
                "DELETE FROM link_drafts WHERE status IN ('saved', 'cancelled') AND created_at < ?",
                createdBeforeMillis);
    }
}
