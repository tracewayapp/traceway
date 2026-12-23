package com.tracewayapp.traceway.agentauth.sso;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.json.GoJson;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.Optional;

/** {@code transactional.OAuthSessionRepository}: sign-ins that are waiting for the provider's callback. */
public interface OAuthSessionRepository {
    static OAuthSessionRepository get() {
        return Repositories.get(OAuthSessionRepository.class);
    }

    Optional<byte[]> find(Handle tx, String id, Instant now);

    void save(Handle tx, String id, byte[] data, Instant expiresAt);

    void delete(Handle tx, String id);

    int pruneExpired(Handle tx, Instant now);

    /** SQLite and PostgreSQL. Times are Go's RFC3339Nano text. */
    final class Sql implements OAuthSessionRepository {
        @Override
        public Optional<byte[]> find(Handle tx, String id, Instant now) {
            return tx.createQuery("SELECT data FROM oauth_sessions WHERE id = :id AND expires_at > :now")
                    .bind("id", id).bind("now", GoJson.formatTime(now)).mapTo(byte[].class).findFirst();
        }

        @Override
        public void save(Handle tx, String id, byte[] data, Instant expiresAt) {
            delete(tx, id);
            tx.createUpdate("INSERT INTO oauth_sessions (id, data, expires_at) VALUES (:id, :data, :expires_at)")
                    .bind("id", id).bind("data", data).bind("expires_at", GoJson.formatTime(expiresAt)).execute();
        }

        @Override
        public void delete(Handle tx, String id) {
            tx.createUpdate("DELETE FROM oauth_sessions WHERE id = :id").bind("id", id).execute();
        }

        @Override
        public int pruneExpired(Handle tx, Instant now) {
            return tx.createUpdate("DELETE FROM oauth_sessions WHERE expires_at < :cutoff")
                    .bind("cutoff", GoJson.formatTime(now)).execute();
        }
    }
}
