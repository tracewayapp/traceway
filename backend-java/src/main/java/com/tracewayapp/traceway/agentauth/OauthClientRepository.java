package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.accounts.AuthTokens;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.json.GoJson;
import org.jdbi.v3.core.Handle;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** {@code transactional.OauthClientRepository}: dynamically registered public clients (RFC 7591). */
interface OauthClientRepository {
    static OauthClientRepository get() {
        return Repositories.get(OauthClientRepository.class);
    }

    void create(Handle tx, OauthClient client);

    Optional<OauthClient> findById(Handle h, String id);

    /** Drops clients older than 30 days that no login or pending code refers to. */
    int pruneStale(Handle tx, Instant now);

    /** {@code models.OauthClient}. */
    record OauthClient(String id, String name, List<String> redirectUris, Instant createdAt) {}

    /** SQLite and PostgreSQL. */
    final class Sql implements OauthClientRepository {
        private static final Duration STALE_AFTER = Duration.ofDays(30);

        record Row(String id, String name, String redirectUris, Instant createdAt) {}

        @Override
        public void create(Handle tx, OauthClient client) {
            tx.createUpdate("INSERT INTO oauth_clients (id, name, redirect_uris, created_at) VALUES (:id, :name, :redirect_uris, :created_at)")
                    .bind("id", client.id()).bind("name", client.name())
                    .bind("redirect_uris", GoJson.encodeString(client.redirectUris()))
                    .bind("created_at", AuthTokens.formatTime(client.createdAt())).execute();
        }

        @Override
        public Optional<OauthClient> findById(Handle h, String id) {
            return h.createQuery("SELECT id, name, redirect_uris, CAST(created_at AS TEXT) AS created_at FROM oauth_clients WHERE id = :id")
                    .bind("id", id).mapTo(Row.class).findFirst()
                    .map(r -> new OauthClient(r.id(), r.name(), Database.stringList(r.redirectUris()), r.createdAt()));
        }

        @Override
        public int pruneStale(Handle tx, Instant now) {
            return tx.createUpdate("""
                            DELETE FROM oauth_clients WHERE created_at < :cutoff
                            AND NOT EXISTS (SELECT 1 FROM refresh_tokens WHERE refresh_tokens.client_id = oauth_clients.id)
                            AND NOT EXISTS (SELECT 1 FROM authorization_codes WHERE authorization_codes.client_id = oauth_clients.id)""")
                    .bind("cutoff", AuthTokens.formatTime(now.minus(STALE_AFTER))).execute();
        }
    }
}
