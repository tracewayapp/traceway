package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.models.authserver.OauthClient;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Public clients that registered themselves (RFC 7591). */
@Repository
public class OauthClientRepository {
    private static final Duration STALE_AFTER = Duration.ofDays(30);

    private final JdbcClient jdbc;

    OauthClientRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private record Row(String id, String name, String redirectUris, Instant createdAt) {}

    public void create(OauthClient client) {
        jdbc.sql("INSERT INTO oauth_clients (id, name, redirect_uris, created_at) VALUES (:id, :name, :redirect_uris, :created_at)")
                .param("id", client.id()).param("name", client.name())
                .param("redirect_uris", Json.encodeString(client.redirectUris()))
                .param("created_at", SqlTimes.fixedNano(client.createdAt())).update();
    }

    public Optional<OauthClient> findById(String id) {
        return jdbc.sql("SELECT id, name, redirect_uris, CAST(created_at AS TEXT) AS created_at FROM oauth_clients WHERE id = :id")
                .param("id", id).query(Row.class).optional()
                .map(r -> new OauthClient(r.id(), r.name(), Database.stringList(r.redirectUris()), r.createdAt()));
    }

    /** Drops clients older than 30 days that no login or pending code refers to. */
    public int pruneStale(Instant now) {
        return jdbc.sql("""
                DELETE FROM oauth_clients WHERE created_at < :cutoff
                AND NOT EXISTS (SELECT 1 FROM refresh_tokens WHERE refresh_tokens.client_id = oauth_clients.id)
                AND NOT EXISTS (SELECT 1 FROM authorization_codes WHERE authorization_codes.client_id = oauth_clients.id)""")
                .param("cutoff", SqlTimes.fixedNano(now.minus(STALE_AFTER))).update();
    }
}
