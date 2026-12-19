package ru.likeit.data;

import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Repository;

import ru.likeit.web.ApiException;

@Repository
public class ItemRelatedStore {
    private static final int LIMIT = 4;
    private final Store store;

    public ItemRelatedStore(Store store) {
        this.store = store;
    }

    public record CardSummary(long id, String title) {}

    public List<CardSummary> findForPublishedItem(long id) {
        List<Map<String, Object>> rows = store.queryForList("""
                WITH source AS (
                    SELECT i.id, i.user_id
                    FROM items i
                    JOIN users u ON u.id = i.user_id AND u.is_active = 1
                    WHERE i.id = ? AND i.is_public = 1
                ), matches AS (
                    SELECT candidate.id, candidate.title, candidate.created_at, COUNT(*) AS shared_tags
                    FROM source
                    JOIN items candidate ON candidate.user_id = source.user_id
                        AND candidate.id <> source.id AND candidate.is_public = 1
                    JOIN item_tags candidate_tag ON candidate_tag.item_id = candidate.id
                    JOIN item_tags source_tag ON source_tag.item_id = source.id
                        AND source_tag.tag_id = candidate_tag.tag_id
                    GROUP BY candidate.id, candidate.title, candidate.created_at
                )
                SELECT matches.id, matches.title
                FROM source LEFT JOIN matches ON TRUE
                ORDER BY matches.shared_tags DESC, datetime(matches.created_at) DESC, matches.id DESC
                LIMIT ?
                """, List.of(id, LIMIT));
        if (rows.isEmpty()) throw new ApiException(404, "Карточка не найдена");
        // LEFT JOIN отличает публичный источник без совпадений от недоступного источника в том же запросе.
        if (rows.getFirst().get("id") == null) return List.of();
        return rows.stream()
                .map(row -> new CardSummary(((Number) row.get("id")).longValue(), (String) row.get("title")))
                .toList();
    }
}
