package ru.likeit.data;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.ColumnMapRowMapper;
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
    private static final int OWN_ITEM_LIMIT = 500;
    private static final String OWN_ITEM_SCOPE = " FROM items i WHERE i.user_id = ?";
    private static final String OWN_ITEM_ORDER = " ORDER BY datetime(i.created_at) DESC, i.id DESC";
    private static final String OWN_ITEM_TAG_FILTER = """
             AND EXISTS (SELECT 1 FROM item_tags it JOIN tags t ON t.id = it.tag_id
                         WHERE it.item_id = i.id AND t.name = ?)""";
    // У карточки без тегов эта часть поискового текста пуста.
    private static final String OWN_ITEM_SEARCH_SELECT = """
            SELECT i.*,
                   i.title || char(10) || i.comment || char(10) || i.place || char(10) ||
                   COALESCE((SELECT group_concat(t.name, char(10)) FROM item_tags it
                             JOIN tags t ON t.id = it.tag_id WHERE it.item_id = i.id), '') AS search_text
            """;

    private final JdbcTemplate jdbc;

    public Store(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @jakarta.annotation.PostConstruct
    void init() {
        // WAL переживёт несколько процессов чтения и снизит блокировки записи
        jdbc.execute("PRAGMA journal_mode = WAL");
        migrateUsersTable();
        migratePhotoDraftsTable();
    }

    private void migratePhotoDraftsTable() {
        boolean hasComment = jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM pragma_table_info('photo_drafts') WHERE name = 'comment')
                """, Boolean.class);
        if (!hasComment) {
            jdbc.execute("ALTER TABLE photo_drafts ADD COLUMN comment TEXT NOT NULL DEFAULT ''");
            log.info("Добавлена колонка photo_drafts.comment");
        }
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
        ensureUniqueTelegram();
        ensureVisionSettings();
    }

    /** Индекс после колонки: старая база ещё не знает telegram_id, когда выполняется schema.sql. */
    private void ensureUniqueTelegram() {
        Long duplicates = jdbc.queryForObject("""
                SELECT COUNT(*) FROM (
                    SELECT telegram_id FROM users
                    WHERE telegram_id IS NOT NULL
                    GROUP BY telegram_id
                    HAVING COUNT(*) > 1
                )
                """, Long.class);
        if (duplicates != null && duplicates > 0) {
            throw new IllegalStateException("Несколько аккаунтов привязаны к одному Telegram");
        }
        jdbc.execute("""
                CREATE UNIQUE INDEX IF NOT EXISTS idx_users_telegram_id
                ON users(telegram_id) WHERE telegram_id IS NOT NULL
                """);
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

    public List<Map<String, Object>> ownItems(long userId, String query, String tag) {
        CardSearch search = CardSearch.of(query);
        boolean filterTag = tag != null && !tag.isBlank();
        List<Object> params = filterTag ? List.of(userId, tag.trim().toLowerCase()) : List.of(userId);
        String scope = OWN_ITEM_SCOPE + (filterTag ? OWN_ITEM_TAG_FILTER : "") + OWN_ITEM_ORDER;
        if (search.isEmpty()) {
            return jdbc.queryForList("SELECT i.*" + scope + " LIMIT " + OWN_ITEM_LIMIT, params.toArray());
        }

        // Лимит применяем к совпадениям, чтобы поиск находил и карточки за пределами обычной выдачи.
        try (var rows = jdbc.queryForStream(OWN_ITEM_SEARCH_SELECT + scope, new ColumnMapRowMapper(), params.toArray())) {
            return rows.filter(item -> search.matches((String) item.get("search_text")))
                    .limit(OWN_ITEM_LIMIT)
                    .toList();
        }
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
        out.put("telegram_linked", u.get("telegram_id") != null);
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

    // --- Привязка действующего аккаунта и фото-черновики бота ---

    public void deleteUnusedLinkTokens(long userId) {
        jdbc.update("DELETE FROM telegram_link_tokens WHERE user_id = ? AND used_at IS NULL", userId);
    }

    public void insertLinkToken(String token, long userId, long expiresAt) {
        jdbc.update(
                "INSERT INTO telegram_link_tokens (token, user_id, expires_at) VALUES (?, ?, ?)",
                token, userId, expiresAt);
    }

    public LinkToken linkToken(String token) {
        List<LinkToken> rows = jdbc.query(
                "SELECT token, user_id, expires_at, used_at FROM telegram_link_tokens WHERE token = ?",
                (rs, row) -> new LinkToken(
                        rs.getString("token"),
                        rs.getLong("user_id"),
                        rs.getLong("expires_at"),
                        rs.getObject("used_at") == null ? null : rs.getLong("used_at")),
                token);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public int markLinkTokenUsed(String token, long usedAt, long now) {
        return jdbc.update("""
                UPDATE telegram_link_tokens SET used_at = ?
                WHERE token = ? AND used_at IS NULL AND expires_at > ?
                """, usedAt, token, now);
    }

    /** Не меняет роль и активность. Привязывает только действующий аккаунт. */
    public int linkTelegram(long userId, long telegramId, String telegramUsername) {
        return jdbc.update("""
                UPDATE users SET telegram_id = ?, telegram_username = ?
                WHERE id = ? AND telegram_id IS NULL AND is_active = 1
                """, telegramId, telegramUsername == null ? "" : telegramUsername, userId);
    }

    public record LinkToken(String token, long userId, long expiresAt, Long usedAt) {
    }

    public record PhotoDraft(
            long id,
            long userId,
            long chatId,
            long telegramId,
            long updateId,
            String filename,
            String title,
            String comment,
            boolean awaitingTitle,
            Long titleUpdateId,
            String status,
            Long itemId,
            long createdAt,
            long expiresAt) {
        /** Без ручного названия версия OCR совпадает с версией исходного фото. */
        public long titleVersion() {
            return titleUpdateId == null ? updateId : titleUpdateId;
        }
    }

    private static final String SELECT_PHOTO_DRAFT = """
            SELECT id, user_id, chat_id, telegram_id, update_id, filename, title, comment, awaiting_title,
                   title_update_id, status, item_id, created_at, expires_at
            FROM photo_drafts
            """;

    public long insertPhotoDraft(long userId, long chatId, long telegramId, long updateId, long messageId,
                                 String filename, String title, String comment, long createdAt, long expiresAt) {
        boolean awaitingTitle = title.isEmpty();
        Long titleUpdateId = awaitingTitle ? null : updateId; // Подпись — уже заданное вручную название.
        return insert("""
                INSERT INTO photo_drafts
                    (user_id, chat_id, telegram_id, update_id, message_id, filename, title, comment, awaiting_title,
                     title_update_id, status, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'open', ?, ?)
                """, userId, chatId, telegramId, updateId, messageId, filename, title, comment,
                awaitingTitle ? 1 : 0, titleUpdateId, createdAt, expiresAt);
    }

    public PhotoDraft photoDraft(long id) {
        return onePhotoDraft(SELECT_PHOTO_DRAFT + " WHERE id = ?", id);
    }

    public PhotoDraft photoDraftByUpdate(long updateId) {
        return onePhotoDraft(SELECT_PHOTO_DRAFT + " WHERE update_id = ?", updateId);
    }

    public PhotoDraft photoDraftByTitleUpdate(long chatId, long telegramId, long updateId) {
        return onePhotoDraft(SELECT_PHOTO_DRAFT + """
                 WHERE chat_id = ? AND telegram_id = ? AND title_update_id = ? AND title_update_id <> update_id
                """, chatId, telegramId, updateId);
    }

    public PhotoDraft openPhotoDraftForReply(long chatId, long telegramId, long messageId, long now) {
        return onePhotoDraft(SELECT_PHOTO_DRAFT + """
                 WHERE chat_id = ? AND telegram_id = ? AND message_id = ? AND status = 'open'
                   AND expires_at > ? AND user_id = (
                       SELECT id FROM users WHERE telegram_id = ? AND is_active = 1
                   )
                """, chatId, telegramId, messageId, now, telegramId);
    }

    public PhotoDraft awaitingPhotoDraft(long chatId, long telegramId, long now) {
        return onePhotoDraft(SELECT_PHOTO_DRAFT + """
                 WHERE chat_id = ? AND telegram_id = ? AND status = 'open' AND awaiting_title = 1
                   AND expires_at > ? AND user_id = (
                       SELECT id FROM users WHERE telegram_id = ? AND is_active = 1
                   )
                 ORDER BY id DESC LIMIT 1
                """, chatId, telegramId, now, telegramId);
    }

    public PhotoDraft latestOpenPhotoDraft(long chatId, long telegramId, long now) {
        return onePhotoDraft(SELECT_PHOTO_DRAFT + """
                 WHERE chat_id = ? AND telegram_id = ? AND status = 'open'
                   AND expires_at > ? AND user_id = (
                       SELECT id FROM users WHERE telegram_id = ? AND is_active = 1
                   )
                 ORDER BY id DESC LIMIT 1
                """, chatId, telegramId, now, telegramId);
    }

    public PhotoDraft photoDraftBeforeUpdate(long chatId, long telegramId, long updateId) {
        return onePhotoDraft(SELECT_PHOTO_DRAFT + """
                 WHERE chat_id = ? AND telegram_id = ? AND update_id < ?
                 ORDER BY update_id DESC LIMIT 1
                """, chatId, telegramId, updateId);
    }

    public List<PhotoDraft> expiredOpenPhotoDrafts(long now) {
        return jdbc.query(SELECT_PHOTO_DRAFT + " WHERE status = 'open' AND expires_at <= ?",
                (rs, row) -> mapPhotoDraft(rs), now);
    }

    public void clearOtherAwaitingTitles(long chatId, long telegramId, long draftId) {
        jdbc.update("""
                UPDATE photo_drafts SET awaiting_title = 0
                WHERE chat_id = ? AND telegram_id = ? AND status = 'open' AND awaiting_title = 1 AND id <> ?
                """, chatId, telegramId, draftId);
    }

    public int setPhotoTitle(long id, String title, long titleUpdateId, long now, boolean explicitReply) {
        return jdbc.update("""
                UPDATE photo_drafts
                SET title = ?, title_update_id = ?, awaiting_title = 0
                WHERE id = ? AND status = 'open' AND expires_at > ? AND title_update_id IS NULL
                  AND (awaiting_title = 1 OR ? = 1)
                """, title, titleUpdateId, id, now, explicitReply ? 1 : 0);
    }

    public int resumePhotoTitle(long id, long now) {
        return jdbc.update("""
                UPDATE photo_drafts SET awaiting_title = 1
                WHERE id = ? AND status = 'open' AND title = '' AND awaiting_title = 0 AND expires_at > ?
                """, id, now);
    }

    /** Ставит распознанное название, только если своего ещё нет. */
    public int fillRecognizedTitle(long id, String title, long now) {
        return jdbc.update("""
                UPDATE photo_drafts SET title = ?
                WHERE id = ? AND status = 'open' AND title = '' AND expires_at > ?
                """, title, id, now);
    }

    public int claimPhotoDraft(long id, long titleVersion, long now) {
        return jdbc.update("""
                UPDATE photo_drafts SET status = 'saving'
                WHERE id = ? AND status = 'open' AND COALESCE(title_update_id, update_id) = ?
                  AND expires_at > ?
                """, id, titleVersion, now);
    }

    public int finishPhotoDraft(long id, long itemId) {
        return jdbc.update("""
                UPDATE photo_drafts SET status = 'saved', item_id = ?, awaiting_title = 0
                WHERE id = ? AND status = 'saving'
                """, itemId, id);
    }

    public int markPhotoDraftCancelled(long id) {
        return jdbc.update(
                "UPDATE photo_drafts SET status = 'cancelled', awaiting_title = 0 WHERE id = ? AND status = 'open'",
                id);
    }

    public boolean isActivePhotoDraftOwner(long userId, long telegramId) {
        return jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM users WHERE id = ? AND telegram_id = ? AND is_active = 1)
                """, Boolean.class, userId, telegramId);
    }

    public String savedPhotoDraftTitle(long itemId, long userId, long telegramId) {
        List<String> titles = jdbc.query("""
                SELECT i.title FROM items i JOIN users u ON u.id = i.user_id
                WHERE i.id = ? AND u.id = ? AND u.telegram_id = ? AND u.is_active = 1
                """, (rs, row) -> rs.getString("title"), itemId, userId, telegramId);
        return titles.isEmpty() ? null : titles.getFirst();
    }

    /** Оставляет ключи повторов и привязку к карточке, но убирает содержимое закрытого черновика. */
    public void compactClosedPhotoDrafts(long expiredBefore) {
        jdbc.update("""
                UPDATE photo_drafts SET title = '', comment = '', filename = ''
                WHERE status IN ('saved', 'cancelled') AND expires_at <= ?
                  AND (title <> '' OR comment <> '' OR filename <> '')
                """, expiredBefore);
    }

    public Map<String, Object> photoItemByFilename(String filename) {
        return first(jdbc.queryForList("""
                SELECT p.filename, i.id AS item_id, i.user_id, i.is_public
                FROM photos p
                JOIN items i ON i.id = p.item_id
                WHERE p.filename = ?
                """, filename));
    }

    private PhotoDraft onePhotoDraft(String sql, Object... args) {
        List<PhotoDraft> rows = jdbc.query(sql, (rs, row) -> mapPhotoDraft(rs), args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static PhotoDraft mapPhotoDraft(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new PhotoDraft(
                rs.getLong("id"),
                rs.getLong("user_id"),
                rs.getLong("chat_id"),
                rs.getLong("telegram_id"),
                rs.getLong("update_id"),
                rs.getString("filename"),
                rs.getString("title"),
                rs.getString("comment"),
                rs.getInt("awaiting_title") != 0,
                rs.getObject("title_update_id") == null ? null : rs.getLong("title_update_id"),
                rs.getString("status"),
                rs.getObject("item_id") == null ? null : rs.getLong("item_id"),
                rs.getLong("created_at"),
                rs.getLong("expires_at"));
    }
}
