package ru.likeit.data;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import jakarta.annotation.PostConstruct;

import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import ru.likeit.web.ApiException;

@Repository
@DependsOnDatabaseInitialization
public class CollectionStore {
    private static final int CARDS_PAGE_SIZE = 25;
    static final RowMapper<Summary> SUMMARY = (rs, row) ->
            new Summary(rs.getLong("id"), rs.getString("title"), rs.getString("share_key"));

    private final JdbcTemplate jdbc;

    public CollectionStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    void installSchema() {
        new ResourceDatabasePopulator(new ClassPathResource("collections-schema.sql"))
                .execute(jdbc.getDataSource());
    }

    public record Summary(long id, String title, String key) {}
    public record EditView(Summary collection, List<EditEntry> entries) {}
    public record EditEntry(long itemId, String title, String caption, boolean published) {}
    public record PublicView(String title, List<PublicEntry> entries) {}
    public record PublicEntry(long itemId, String title, String caption, String photoUrl) {}
    public record Draft(String title, List<DraftEntry> entries) {}
    public record DraftEntry(long itemId, String caption) {}
    public record Choices(List<CardChoice> cards, boolean hasMore) {}
    public record CardChoice(long id, String title) {}

    public List<Summary> list(long owner) {
        return jdbc.query("""
                SELECT id, title, share_key FROM card_collections WHERE owner_id = ? ORDER BY id DESC
                """, SUMMARY, owner);
    }

    public Choices choices(long owner, String search, int offset) {
        CardSearch query = CardSearch.of(search);
        try (var cards = jdbc.queryForStream("""
                SELECT id, title FROM items WHERE user_id = ? AND is_public = 1 ORDER BY id DESC
                """, (rs, row) -> new CardChoice(rs.getLong("id"), rs.getString("title")), owner)) {
            var matches = cards.filter(card -> query.matches(card.title()))
                    .skip(offset).limit(CARDS_PAGE_SIZE + 1L).toList();
            return matches.size() > CARDS_PAGE_SIZE
                    ? new Choices(matches.subList(0, CARDS_PAGE_SIZE), true)
                    : new Choices(matches, false);
        }
    }

    @Transactional(readOnly = true)
    public EditView editView(long owner, long id) {
        Summary summary = one(jdbc.query("""
                SELECT id, title, share_key FROM card_collections WHERE id = ? AND owner_id = ?
                """, SUMMARY, id, owner));
        List<EditEntry> entries = jdbc.query("""
                SELECT i.id, i.title, i.is_public, e.caption
                FROM card_collection_entries e
                JOIN items i ON i.id = e.item_id AND i.user_id = ?
                WHERE e.collection_id = ?
                ORDER BY e.position
                """, (rs, row) -> new EditEntry(rs.getLong("id"), rs.getString("title"),
                rs.getString("caption"), rs.getInt("is_public") == 1), owner, id);
        return new EditView(summary, entries);
    }

    @Transactional(readOnly = true)
    public PublicView shared(String key) {
        Summary summary = one(jdbc.query("""
                SELECT c.id, c.title, c.share_key FROM card_collections c
                JOIN users u ON u.id = c.owner_id AND u.is_active = 1
                WHERE c.share_key = ?
                """, SUMMARY, key));
        List<PublicEntry> entries = jdbc.query("""
                SELECT i.id, i.title, e.caption,
                       (SELECT '/uploads/' || p.filename FROM photos p
                        WHERE p.item_id = i.id ORDER BY p.id LIMIT 1) AS photo_url
                FROM (
                    SELECT e.item_id, c.owner_id AS card_owner, e.caption, 0 AS section, e.position AS sort_order
                    FROM card_collections c
                    JOIN card_collection_entries e ON e.collection_id = c.id
                    WHERE c.id = ?
                    UNION ALL
                    SELECT e.item_id, m.user_id, e.caption, 1, e.id
                    FROM card_collection_contributions e
                    JOIN card_collection_members m ON m.collection_id = e.collection_id AND m.user_id = e.member_id
                    JOIN users u ON u.id = m.user_id AND u.is_active = 1
                    WHERE e.collection_id = ?
                ) e
                JOIN items i ON i.id = e.item_id AND i.user_id = e.card_owner AND i.is_public = 1
                ORDER BY e.section, e.sort_order
                """, (rs, row) -> new PublicEntry(rs.getLong("id"), rs.getString("title"),
                rs.getString("caption"), rs.getString("photo_url")), summary.id(), summary.id());
        return new PublicView(summary.title(), entries);
    }

    @Transactional
    public Summary create(long owner, Draft draft) {
        String key = UUID.randomUUID().toString();
        long id = jdbc.queryForObject("""
                INSERT INTO card_collections (owner_id, share_key, title) VALUES (?, ?, ?) RETURNING id
                """, Long.class, owner, key, draft.title());
        replaceEntries(owner, id, draft.entries());
        return new Summary(id, draft.title(), key);
    }

    @Transactional
    public Summary update(long owner, long id, Draft draft) {
        String key = one(jdbc.query("""
                UPDATE card_collections SET title = ? WHERE id = ? AND owner_id = ? RETURNING share_key
                """, (rs, row) -> rs.getString("share_key"), draft.title(), id, owner));
        replaceEntries(owner, id, draft.entries());
        return new Summary(id, draft.title(), key);
    }

    public String rotate(long owner, long id) {
        String key = UUID.randomUUID().toString();
        requireChanged(jdbc.update("UPDATE card_collections SET share_key = ? WHERE id = ? AND owner_id = ?",
                key, id, owner));
        return key;
    }

    public void delete(long owner, long id) {
        requireChanged(jdbc.update("DELETE FROM card_collections WHERE id = ? AND owner_id = ?", id, owner));
    }

    private void replaceEntries(long owner, long id, List<DraftEntry> entries) {
        List<Object[]> rows = new ArrayList<>();
        for (DraftEntry entry : entries) {
            // Скрытую после публикации свою карточку можно оставить, но не добавить заново.
            int allowed = jdbc.queryForObject("""
                    SELECT EXISTS (
                      SELECT 1 FROM items i WHERE i.id = ? AND i.user_id = ?
                        AND (i.is_public = 1 OR EXISTS (
                          SELECT 1 FROM card_collection_entries e WHERE e.collection_id = ? AND e.item_id = i.id
                        ))
                    )
                    """, Integer.class, entry.itemId(), owner, id);
            if (allowed == 0) {
                throw new ApiException(400, "Добавлять можно только свои публичные карточки. Проверьте выбранные карточки.");
            }
            rows.add(new Object[]{id, entry.itemId(), rows.size(), entry.caption()});
        }
        jdbc.update("DELETE FROM card_collection_entries WHERE collection_id = ?", id);
        jdbc.batchUpdate("""
                INSERT INTO card_collection_entries (collection_id, item_id, position, caption) VALUES (?, ?, ?, ?)
                """, rows);
    }

    static <T> T one(List<T> rows) {
        if (rows.isEmpty()) throw notFound();
        return rows.getFirst();
    }

    private static void requireChanged(int rows) {
        if (rows != 1) throw notFound();
    }

    static ApiException notFound() {
        return new ApiException(404, "Подборка не найдена");
    }
}
