package ru.likeit.data;

import static ru.likeit.data.CollectionStore.SUMMARY;
import static ru.likeit.data.CollectionStore.notFound;
import static ru.likeit.data.CollectionStore.one;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import ru.likeit.data.CollectionStore.EditEntry;
import ru.likeit.data.CollectionStore.EditView;
import ru.likeit.data.CollectionStore.Summary;
import ru.likeit.web.ApiException;

@Repository
public class CollectionCollaborationStore {
    private static final long INVITE_TTL_SECONDS = Duration.ofDays(7).toSeconds();
    private static final int MAX_MEMBERS = 10;
    private static final int MAX_CONTRIBUTIONS = 25;

    private final JdbcTemplate jdbc;

    public CollectionCollaborationStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Member(long id, String name) {}
    public record Management(String title, List<Member> members, Long invitationExpiresAt) {}
    public record Invitation(String token, long expiresAt) {}
    public record InvitePreview(String title, Long joinedCollectionId) {}
    public record JoinResult(long collectionId) {}

    @Transactional(readOnly = true)
    public Management management(long owner, long collectionId) {
        Summary summary = ownerCollection(owner, collectionId);
        List<Member> members = jdbc.query("""
                SELECT u.id, COALESCE(NULLIF(u.display_name, ''), u.username) AS name
                FROM card_collection_members m JOIN users u ON u.id = m.user_id
                WHERE m.collection_id = ? ORDER BY name, u.id
                """, (rs, row) -> new Member(rs.getLong("id"), rs.getString("name")), collectionId);
        Long expiresAt = jdbc.queryForObject("""
                SELECT (SELECT expires_at FROM card_collection_invites
                        WHERE collection_id = ? AND accepted_by IS NULL AND expires_at > unixepoch())
                """, Long.class, collectionId);
        return new Management(summary.title(), members, expiresAt);
    }

    public Invitation issue(long owner, long collectionId) {
        String token = UUID.randomUUID().toString();
        return one(jdbc.query("""
                INSERT INTO card_collection_invites (collection_id, token_digest, expires_at)
                SELECT id, ?, unixepoch() + ? FROM card_collections WHERE id = ? AND owner_id = ?
                ON CONFLICT (collection_id) DO UPDATE
                    SET token_digest = excluded.token_digest, expires_at = excluded.expires_at, accepted_by = NULL
                RETURNING expires_at
                """, (rs, row) -> new Invitation(token, rs.getLong("expires_at")),
                tokenDigest(token), INVITE_TTL_SECONDS, collectionId, owner));
    }

    @Transactional
    public void revoke(long owner, long collectionId) {
        ownerCollection(owner, collectionId);
        jdbc.update("DELETE FROM card_collection_invites WHERE collection_id = ?", collectionId);
    }

    public InvitePreview preview(long actor, String token) {
        InviteState state = inviteState(actor, tokenDigest(token));
        return new InvitePreview(state.title(), readyToAccept(actor, state) ? null : state.id());
    }

    @Transactional
    public JoinResult accept(long actor, String token) {
        byte[] digest = tokenDigest(token);
        // Сразу берём право записи: одновременно присоединиться по одному токену
        // не могут двое, а при сбое вставки отметка об использовании откатится.
        List<Long> claimed = jdbc.query("""
                UPDATE card_collection_invites AS inv SET accepted_by = ?
                WHERE inv.token_digest = ? AND inv.accepted_by IS NULL AND inv.expires_at > unixepoch()
                  AND EXISTS (
                      SELECT 1 FROM card_collections c
                      JOIN users owner ON owner.id = c.owner_id AND owner.is_active = 1
                      JOIN users actor ON actor.id = ? AND actor.is_active = 1
                      WHERE c.id = inv.collection_id AND c.owner_id <> actor.id
                  )
                  AND NOT EXISTS (SELECT 1 FROM card_collection_members m
                                  WHERE m.collection_id = inv.collection_id AND m.user_id = ?)
                  AND (SELECT count(*) FROM card_collection_members m
                       WHERE m.collection_id = inv.collection_id) < ?
                RETURNING collection_id
                """, (rs, row) -> rs.getLong("collection_id"), actor, digest, actor, actor, MAX_MEMBERS);
        if (claimed.isEmpty()) {
            InviteState state = inviteState(actor, digest);
            if (!readyToAccept(actor, state)) return new JoinResult(state.id());
            throw new ApiException(409, "Не удалось принять приглашение. Попробуйте ещё раз.");
        }
        long id = claimed.getFirst();
        jdbc.update("INSERT INTO card_collection_members (collection_id, user_id) VALUES (?, ?)", id, actor);
        return new JoinResult(id);
    }

    public List<Summary> participating(long member) {
        return jdbc.query("""
                SELECT c.id, c.title, c.share_key FROM card_collection_members m
                JOIN card_collections c ON c.id = m.collection_id
                JOIN users owner ON owner.id = c.owner_id AND owner.is_active = 1
                JOIN users actor ON actor.id = m.user_id AND actor.is_active = 1
                WHERE m.user_id = ? ORDER BY c.id DESC
                """, SUMMARY, member);
    }

    @Transactional(readOnly = true)
    public EditView participation(long member, long collectionId) {
        Summary collection = memberCollection(member, collectionId);
        List<EditEntry> entries = jdbc.query("""
                SELECT i.id, i.title, i.is_public, e.caption
                FROM card_collection_contributions e
                JOIN items i ON i.id = e.item_id AND i.user_id = e.member_id
                WHERE e.collection_id = ? AND e.member_id = ? ORDER BY e.id
                """, (rs, row) -> new EditEntry(rs.getLong("id"), rs.getString("title"),
                rs.getString("caption"), rs.getInt("is_public") == 1), collectionId, member);
        return new EditView(collection, entries);
    }

    @Transactional
    public void contribute(long member, long collectionId, long itemId, String caption) {
        memberCollection(member, collectionId);
        int changed = jdbc.update("""
                INSERT INTO card_collection_contributions (collection_id, member_id, item_id, caption)
                SELECT ?, ?, i.id, ? FROM items i WHERE i.id = ? AND i.user_id = ? AND i.is_public = 1
                AND (
                    EXISTS (SELECT 1 FROM card_collection_contributions e
                            WHERE e.collection_id = ? AND e.member_id = ? AND e.item_id = i.id)
                    OR (SELECT count(*) FROM card_collection_contributions e
                        WHERE e.collection_id = ? AND e.member_id = ?) < ?
                )
                ON CONFLICT (collection_id, member_id, item_id) DO UPDATE SET caption = excluded.caption
                """, collectionId, member, caption, itemId, member,
                collectionId, member, collectionId, member, MAX_CONTRIBUTIONS);
        if (changed == 1) return;
        if (jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM items WHERE id = ? AND user_id = ? AND is_public = 1)
                """, Integer.class, itemId, member) == 1) {
            throw new ApiException(409, "В одну подборку можно добавить не более 25 своих карточек");
        }
        throw new ApiException(400, "Добавлять можно только свои публичные карточки");
    }

    @Transactional
    public void removeContribution(long member, long collectionId, long itemId) {
        memberCollection(member, collectionId);
        jdbc.update("""
                DELETE FROM card_collection_contributions WHERE collection_id = ? AND member_id = ? AND item_id = ?
                """, collectionId, member, itemId);
    }

    public void leave(long member, long collectionId) {
        deleteMembership(collectionId, member);
    }

    @Transactional
    public void removeMember(long owner, long collectionId, long member) {
        ownerCollection(owner, collectionId);
        deleteMembership(collectionId, member);
    }

    private void deleteMembership(long collectionId, long member) {
        jdbc.update("DELETE FROM card_collection_members WHERE collection_id = ? AND user_id = ?", collectionId, member);
    }

    private Summary ownerCollection(long owner, long collectionId) {
        return one(jdbc.query("SELECT id, title, share_key FROM card_collections WHERE id = ? AND owner_id = ?",
                SUMMARY, collectionId, owner));
    }

    private Summary memberCollection(long member, long collectionId) {
        return one(jdbc.query("""
                SELECT c.id, c.title, c.share_key FROM card_collections c
                JOIN users owner ON owner.id = c.owner_id AND owner.is_active = 1
                JOIN card_collection_members m ON m.collection_id = c.id
                JOIN users actor ON actor.id = m.user_id AND actor.is_active = 1
                WHERE c.id = ? AND m.user_id = ?
                """, SUMMARY, collectionId, member));
    }

    private record InviteState(long id, String title, long owner, Long acceptedBy, boolean member, int memberCount) {}

    private InviteState inviteState(long actor, byte[] digest) {
        var matches = jdbc.query("""
                SELECT c.id, c.title, c.owner_id, inv.accepted_by,
                       EXISTS (SELECT 1 FROM card_collection_members m
                               WHERE m.collection_id = c.id AND m.user_id = ?) AS member,
                       (SELECT count(*) FROM card_collection_members m WHERE m.collection_id = c.id) AS member_count
                FROM card_collection_invites inv
                JOIN card_collections c ON c.id = inv.collection_id
                JOIN users owner ON owner.id = c.owner_id AND owner.is_active = 1
                JOIN users actor ON actor.id = ? AND actor.is_active = 1
                WHERE inv.token_digest = ? AND inv.expires_at > unixepoch()
                """, (rs, row) -> {
            long acceptedBy = rs.getLong("accepted_by");
            Long recipient = rs.wasNull() ? null : acceptedBy;
            return new InviteState(rs.getLong("id"), rs.getString("title"), rs.getLong("owner_id"),
                    recipient, rs.getBoolean("member"), rs.getInt("member_count"));
        }, actor, actor, digest);
        if (matches.isEmpty()) throw invalidInvitation();
        return matches.getFirst();
    }

    private static boolean readyToAccept(long actor, InviteState state) {
        if (state.acceptedBy() != null) {
            if (state.acceptedBy() == actor && state.member()) return false;
            throw invalidInvitation();
        }
        if (state.owner() == actor) throw new ApiException(409, "Вы владелец этой подборки");
        if (state.member()) throw new ApiException(409, "Вы уже участвуете в этой подборке");
        if (state.memberCount() >= MAX_MEMBERS) {
            throw new ApiException(409, "В этой подборке уже 10 участников");
        }
        return true;
    }

    private static ApiException invalidInvitation() {
        return new ApiException(404, "Приглашение недействительно, уже использовано или истекло");
    }

    private static byte[] tokenDigest(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 недоступен", e);
        }
    }
}
