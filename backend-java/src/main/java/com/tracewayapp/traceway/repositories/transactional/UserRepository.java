package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.models.accounts.User;
import java.time.Instant;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQLite and PostgreSQL. */
@Repository
public class UserRepository {
    private static final String SELECT = "SELECT " + User.COLUMNS + " FROM users";

    private final JdbcClient jdbc;

    UserRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<User> findByEmail(String email) {
        return jdbc.sql(SELECT + " WHERE email = :email").param("email", email).query(User.class).optional();
    }

    public Optional<User> findByEmailIgnoreCase(String email) {
        return jdbc.sql(SELECT + " WHERE LOWER(email) = LOWER(:email) LIMIT 1")
                .param("email", email).query(User.class).optional();
    }

    public Optional<User> findById(int id) {
        return jdbc.sql(SELECT + " WHERE id = :id").param("id", id).query(User.class).optional();
    }

    public Optional<User> findByOAuth(String provider, String providerUserId) {
        return jdbc.sql(SELECT + " WHERE oauth_provider = :provider AND oauth_user_id = :uid")
                .param("provider", provider).param("uid", providerUserId).query(User.class).optional();
    }

    public User create(String email, String name, String hashedPassword) {
        Instant now = Instant.now();
        int id = insert(email, name, hashedPassword, now, null, null, null);
        return new User(id, email, name, hashedPassword, now, null, null, null, null);
    }

    public User createOAuth(String email, String name, String provider, String providerUserId, String avatarUrl) {
        Instant now = Instant.now();
        String avatar = avatarUrl == null || avatarUrl.isEmpty() ? null : avatarUrl;
        int id = insert(email, name, "", now, provider, providerUserId, avatar);
        return new User(id, email, name, "", now, provider, providerUserId, avatar, null);
    }

    private int insert(String email, String name, String password, Instant createdAt, @Nullable String provider,
            @Nullable String providerUserId, @Nullable String avatar) {
        return jdbc.sql("""
                        INSERT INTO users (email, name, password, created_at, oauth_provider, oauth_user_id, avatar_url)
                        VALUES (:email, :name, :password, :created_at, :provider, :uid, :avatar)
                        RETURNING id""")
                .param("email", email)
                .param("name", name)
                .param("password", password)
                .param("created_at", createdAt)
                .param("provider", provider)
                .param("uid", providerUserId)
                .param("avatar", avatar)
                .query(Integer.class)
                .single();
    }

    public void linkOAuth(int userId, String provider, String providerUserId, String avatarUrl) {
        jdbc.sql("""
                        UPDATE users
                        SET oauth_provider = :provider, oauth_user_id = :uid, avatar_url = COALESCE(:avatar, avatar_url)
                        WHERE id = :id""")
                .param("provider", provider).param("uid", providerUserId)
                .param("avatar", avatarUrl == null || avatarUrl.isEmpty() ? null : avatarUrl)
                .param("id", userId).update();
    }

    /** Records a proof of the address; ignored for any other address or when already verified. */
    public void markEmailVerified(int userId, String email) {
        jdbc.sql("""
                        UPDATE users SET email_verified_at = :now
                        WHERE id = :id AND LOWER(email) = LOWER(:email) AND email_verified_at IS NULL""")
                .param("now", Instant.now()).param("id", userId).param("email", email).update();
    }

    public boolean hasUsers() {
        return jdbc.sql("SELECT COUNT(*) as count FROM users").query(Integer.class).single() > 0;
    }

    public void setPasswordResetToken(int userId, String token, Instant expiresAt) {
        jdbc.sql("""
                        UPDATE users
                        SET password_reset_token = :token, password_reset_expires_at = :expires,
                            password_reset_requested_at = :now
                        WHERE id = :id""")
                .param("token", token).param("expires", expiresAt).param("now", Instant.now()).param("id", userId).update();
    }

    /** The account the reset token was made for, unless the token expired by then. */
    public Optional<User> findByPasswordResetToken(String token, Instant now) {
        // Not compared in SQL: Go wrote the time in the zone of its host up to 2.1.21, and SQLite compares the text.
        return jdbc.sql("SELECT id, password_reset_expires_at AS expires_at FROM users WHERE password_reset_token = :token")
                .param("token", token).query(PasswordReset.class).optional()
                .filter(reset -> reset.expiresAt() != null && !reset.expiresAt().isBefore(now))
                .flatMap(reset -> findById(reset.id()));
    }

    private record PasswordReset(int id, @Nullable Instant expiresAt) {}

    /** Sets the new password and uses up the token it was reset with. */
    public void resetPassword(int userId, String hashedPassword) {
        jdbc.sql("""
                        UPDATE users
                        SET password = :password, password_reset_token = NULL, password_reset_expires_at = NULL,
                            password_reset_requested_at = NULL
                        WHERE id = :id""")
                .param("password", hashedPassword).param("id", userId).update();
    }
}
