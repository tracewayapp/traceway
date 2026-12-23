package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.db.Repositories;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.Optional;

/** {@code transactional.UserPreferenceRepository}: one JSON value per (user, key). */
public interface UserPreferenceRepository {
    static UserPreferenceRepository get() {
        return Repositories.get(UserPreferenceRepository.class);
    }

    /** The stored JSON value of a preference. */
    Optional<String> find(Handle tx, int userId, String key);

    void upsert(Handle tx, int userId, String key, String value, Instant now);

    /** SQLite and PostgreSQL. */
    final class Sql implements UserPreferenceRepository {
        @Override
        public Optional<String> find(Handle tx, int userId, String key) {
            return tx.createQuery("SELECT value FROM user_preferences WHERE user_id = :user_id AND pref_key = :pref_key")
                    .bind("user_id", userId).bind("pref_key", key).mapTo(String.class).findFirst();
        }

        @Override
        public void upsert(Handle tx, int userId, String key, String value, Instant now) {
            tx.createUpdate("""
                            INSERT INTO user_preferences (user_id, pref_key, value, updated_at)
                            VALUES (:user_id, :pref_key, :value, :updated_at)
                            ON CONFLICT (user_id, pref_key) DO UPDATE SET value = :value, updated_at = :updated_at""")
                    .bind("user_id", userId).bind("pref_key", key).bind("value", value).bind("updated_at", now).execute();
        }
    }
}
