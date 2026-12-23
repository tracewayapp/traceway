package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.accounts.Models.ActivePat;
import com.tracewayapp.traceway.accounts.Models.PersonalAccessToken;
import com.tracewayapp.traceway.db.Repositories;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** {@code transactional.PersonalAccessTokenRepository}. */
public interface PersonalAccessTokenRepository {
    static PersonalAccessTokenRepository get() {
        return Repositories.get(PersonalAccessTokenRepository.class);
    }

    void create(Handle tx, String id, String token, String prefix, int userId, String name, String scope, Instant expiresAt);

    /** The token when it exists, is not revoked and has not expired. */
    Optional<ActivePat> findActiveByToken(Handle h, String token);

    List<PersonalAccessToken> listByUser(Handle h, int userId);

    int revoke(Handle tx, String id, int userId);

    int pruneExpired(Handle tx, Instant now);

    void touchLastUsed(Handle tx, String id, Instant usedAt);

    /** SQLite and PostgreSQL. */
    final class Sql implements PersonalAccessTokenRepository {
        @Override
        public void create(Handle tx, String id, String token, String prefix, int userId, String name, String scope, Instant expiresAt) {
            tx.createUpdate("""
                            INSERT INTO personal_access_tokens (id, token_hash, prefix, user_id, name, scope, revoked, expires_at, created_at)
                            VALUES (:id, :hash, :prefix, :user_id, :name, :scope, :revoked, :expires_at, :created_at)""")
                    .bind("id", id).bind("hash", AuthTokens.hash(token)).bind("prefix", prefix).bind("user_id", userId)
                    .bind("name", name).bind("scope", scope).bind("revoked", false)
                    .bind("expires_at", expiresAt == null ? null : AuthTokens.formatTime(expiresAt))
                    .bind("created_at", AuthTokens.formatTime(Instant.now()))
                    .execute();
        }

        record Row(String id, int userId, String scope, boolean revoked, String expiresAt, String lastUsedAt, String email) {}

        @Override
        public Optional<ActivePat> findActiveByToken(Handle h, String token) {
            Optional<Row> row = h.createQuery("""
                            SELECT p.id, p.user_id, p.scope, p.revoked, CAST(p.expires_at AS TEXT) AS expires_at, CAST(p.last_used_at AS TEXT) AS last_used_at, u.email
                            FROM personal_access_tokens p
                            JOIN users u ON u.id = p.user_id
                            WHERE p.token_hash = :hash""")
                    .bind("hash", AuthTokens.hash(token)).mapTo(Row.class).findFirst();
            if (row.isEmpty() || row.get().revoked()) {
                return Optional.empty();
            }
            Instant expiry = AuthTokens.parseTime(row.get().expiresAt());
            if (expiry != null && Instant.now().isAfter(expiry)) {
                return Optional.empty();
            }
            Row r = row.get();
            return Optional.of(new ActivePat(r.id(), r.userId(), r.email(), r.scope(), AuthTokens.parseTime(r.lastUsedAt())));
        }

        record ListRow(String id, String prefix, String name, String scope, String lastUsedAt, String expiresAt, String createdAt) {}

        @Override
        public List<PersonalAccessToken> listByUser(Handle h, int userId) {
            List<ListRow> rows = h.createQuery("""
                            SELECT id, prefix, name, scope, CAST(last_used_at AS TEXT) AS last_used_at, CAST(expires_at AS TEXT) AS expires_at, CAST(created_at AS TEXT) AS created_at
                            FROM personal_access_tokens
                            WHERE user_id = :user_id AND revoked = :revoked
                            ORDER BY created_at DESC""")
                    .bind("user_id", userId).bind("revoked", false).mapTo(ListRow.class).list();
            List<PersonalAccessToken> out = new ArrayList<>(rows.size());
            for (ListRow r : rows) {
                out.add(new PersonalAccessToken(r.id(), r.prefix(), r.name(), r.scope(), AuthTokens.parseTime(r.lastUsedAt()),
                        AuthTokens.parseTime(r.expiresAt()), AuthTokens.parseTime(r.createdAt())));
            }
            return out;
        }

        @Override
        public int revoke(Handle tx, String id, int userId) {
            return tx.createUpdate("UPDATE personal_access_tokens SET revoked = :revoked WHERE id = :id AND user_id = :user_id AND revoked = :active")
                    .bind("revoked", true).bind("id", id).bind("user_id", userId).bind("active", false).execute();
        }

        @Override
        public int pruneExpired(Handle tx, Instant now) {
            return tx.createUpdate("DELETE FROM personal_access_tokens WHERE revoked = :revoked OR (expires_at IS NOT NULL AND expires_at < :cutoff)")
                    .bind("revoked", true).bind("cutoff", AuthTokens.formatTime(now)).execute();
        }

        @Override
        public void touchLastUsed(Handle tx, String id, Instant usedAt) {
            tx.createUpdate("UPDATE personal_access_tokens SET last_used_at = :used WHERE id = :id")
                    .bind("used", AuthTokens.formatTime(usedAt)).bind("id", id).execute();
        }
    }
}
