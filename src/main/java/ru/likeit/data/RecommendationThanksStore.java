package ru.likeit.data;

import java.util.Optional;

import jakarta.annotation.PostConstruct;

import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import ru.likeit.web.ApiException;

@Repository
@DependsOnDatabaseInitialization
public class RecommendationThanksStore {

    private static final String OWN_TRIAL = """
            FROM want_trials trial
            JOIN items copy ON copy.id = trial.item_id AND copy.user_id = trial.user_id
            JOIN users sender ON sender.id = trial.user_id AND sender.is_active = 1
            JOIN items source ON source.id = trial.source_item_id
                AND source.user_id <> trial.user_id
            JOIN users author ON author.id = source.user_id
            WHERE trial.item_id = ? AND trial.user_id = ?
            """;
    private static final String AVAILABLE = "source.is_public = 1 AND author.is_active = 1";

    private final JdbcTemplate jdbc;

    public RecommendationThanksStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    void installSchema() {
        new ResourceDatabasePopulator(new ClassPathResource("recommendation-thanks-schema.sql"))
                .execute(jdbc.getDataSource());
    }

    /** Пусто, если эта карточка не даёт отправителю права менять благодарность. */
    public Optional<Boolean> sentState(long itemId, long senderId) {
        return state(itemId, senderId)
                .filter(s -> s.available() || s.thanked())
                .map(SenderState::thanked);
    }

    private record SenderState(boolean available, boolean thanked) {}

    private Optional<SenderState> state(long itemId, long senderId) {
        return jdbc.query("""
                SELECT (%s) AS available, EXISTS (
                    SELECT 1 FROM recommendation_thanks thanks
                    WHERE thanks.source_item_id = trial.source_item_id AND thanks.sender_id = trial.user_id
                ) AS thanked
                """.formatted(AVAILABLE) + OWN_TRIAL,
                (rs, row) -> new SenderState(rs.getBoolean("available"), rs.getBoolean("thanked")),
                itemId, senderId).stream().findFirst();
    }

    public long countForOwner(long itemId, long ownerId) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM recommendation_thanks thanks
                JOIN items source ON source.id = thanks.source_item_id
                WHERE source.id = ? AND source.user_id = ?
                """, Long.class, itemId, ownerId);
    }

    @Transactional
    public boolean setSent(long itemId, long senderId, boolean thanked) {
        // Сначала условная запись: eligibility проверяется в том же SQL, без гонки read → write в SQLite.
        if (thanked) {
            jdbc.update("""
                    INSERT INTO recommendation_thanks (source_item_id, sender_id, trial_item_id)
                    SELECT trial.source_item_id, trial.user_id, trial.item_id
                    """ + OWN_TRIAL + "AND " + AVAILABLE
                    + " ON CONFLICT (source_item_id, sender_id) DO NOTHING", itemId, senderId);
        } else {
            // Отозвать свой вклад можно и после того, как оригинал стал недоступен.
            jdbc.update("""
                    DELETE FROM recommendation_thanks WHERE (source_item_id, sender_id) IN (
                        SELECT trial.source_item_id, trial.user_id
                    """ + OWN_TRIAL + ")", itemId, senderId);
        }

        return state(itemId, senderId).filter(s -> !thanked || s.available())
                .orElseThrow(() -> new ApiException(404, "Благодарность недоступна для этой карточки"))
                .available();
    }
}
