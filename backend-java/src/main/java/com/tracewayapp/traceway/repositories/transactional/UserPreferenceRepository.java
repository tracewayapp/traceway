package com.tracewayapp.traceway.repositories.transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** One JSON value for each key a user has a preference under. SQLite and PostgreSQL. */
@Repository
public class UserPreferenceRepository {
    private final JdbcClient jdbc;

    UserPreferenceRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<String> find(int userId, String key) {
        return jdbc.sql("SELECT value FROM user_preferences WHERE user_id = :user_id AND pref_key = :pref_key")
                .param("user_id", userId).param("pref_key", key).query(String.class).optional();
    }

    public void upsert(int userId, String key, String value) {
        jdbc.sql("""
                        INSERT INTO user_preferences (user_id, pref_key, value, updated_at)
                        VALUES (:user_id, :pref_key, :value, :updated_at)
                        ON CONFLICT (user_id, pref_key) DO UPDATE SET value = :value, updated_at = :updated_at""")
                .param("user_id", userId).param("pref_key", key).param("value", value)
                .param("updated_at", Instant.now().truncatedTo(ChronoUnit.MICROS)).update();
    }
}
