package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.json.Json;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Sign-ins that are waiting for the provider's callback. */
@Repository
public class OAuthSessionRepository {
    private final JdbcClient jdbc;

    OAuthSessionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<byte[]> find(String id, Instant now) {
        return jdbc.sql("SELECT data FROM oauth_sessions WHERE id = :id AND expires_at > :now")
                .param("id", id).param("now", Json.formatTime(now)).query(byte[].class).optional();
    }

    public void save(String id, byte[] data, Instant expiresAt) {
        delete(id);
        jdbc.sql("INSERT INTO oauth_sessions (id, data, expires_at) VALUES (:id, :data, :expires_at)")
                .param("id", id).param("data", data).param("expires_at", Json.formatTime(expiresAt)).update();
    }

    public void delete(String id) {
        jdbc.sql("DELETE FROM oauth_sessions WHERE id = :id").param("id", id).update();
    }

    public int pruneExpired(Instant now) {
        return jdbc.sql("DELETE FROM oauth_sessions WHERE expires_at < :cutoff")
                .param("cutoff", Json.formatTime(now)).update();
    }
}
