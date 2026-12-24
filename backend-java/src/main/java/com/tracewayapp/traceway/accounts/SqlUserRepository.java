package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.accounts.Models.User;
import com.tracewayapp.traceway.accounts.Models.UserWithReset;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.Optional;

/** SQLite and PostgreSQL. */
@Singleton
public final class SqlUserRepository implements UserRepository {
    private static final String SELECT = "SELECT " + User.COLUMNS + " FROM users";

    @Inject
    SqlUserRepository() {
}

    @Override
    public Optional<User> findByEmail(Handle tx, String email) {
        return tx.createQuery(SELECT + " WHERE email = :email").bind("email", email).mapTo(User.class).findFirst();
    }

    @Override
    public Optional<User> findByEmailIgnoreCase(Handle tx, String email) {
        return tx.createQuery(SELECT + " WHERE LOWER(email) = LOWER(:email)").bind("email", email).mapTo(User.class).findFirst();
    }

    @Override
    public Optional<User> findById(Handle tx, int id) {
        return tx.createQuery(SELECT + " WHERE id = :id").bind("id", id).mapTo(User.class).findFirst();
    }

    @Override
    public Optional<User> findByOAuth(Handle tx, String provider, String providerUserId) {
        return tx.createQuery(SELECT + " WHERE oauth_provider = :provider AND oauth_user_id = :uid")
                .bind("provider", provider).bind("uid", providerUserId).mapTo(User.class).findFirst();
    }

    @Override
    public User create(Handle tx, String email, String name, String hashedPassword) {
        Instant now = Instant.now();
        int id = insert(tx, email, name, hashedPassword, now, null, null, null);
        return new User(id, email, name, hashedPassword, now, null, null, null, null);
    }

    @Override
    public User createOAuth(Handle tx, String email, String name, String provider, String providerUserId, String avatarUrl) {
        Instant now = Instant.now();
        String avatar = avatarUrl == null || avatarUrl.isEmpty() ? null : avatarUrl;
        int id = insert(tx, email, name, "", now, provider, providerUserId, avatar);
        return new User(id, email, name, "", now, provider, providerUserId, avatar, null);
    }

    /** {@code lit.Insert[models.User]}: every column of the struct. */
    private static int insert(Handle tx, String email, String name, String password, Instant createdAt, String provider,
                              String providerUserId, String avatar) {
        return tx.createUpdate("""
                        INSERT INTO users (email, name, password, created_at, password_reset_token, password_reset_expires_at, password_reset_requested_at, oauth_provider, oauth_user_id, email_verified_at, avatar_url)
                        VALUES (:email, :name, :password, :created_at, NULL, NULL, NULL, :provider, :uid, NULL, :avatar)""")
                .bind("email", email)
                .bind("name", name)
                .bind("password", password)
                .bind("created_at", createdAt)
                .bind("provider", provider)
                .bind("uid", providerUserId)
                .bind("avatar", avatar)
                .executeAndReturnGeneratedKeys("id")
                .mapTo(Integer.class)
                .one();
    }

    @Override
    public void linkOAuth(Handle tx, int userId, String provider, String providerUserId, String avatarUrl) {
        tx.createUpdate("UPDATE users SET oauth_provider = :provider, oauth_user_id = :uid, avatar_url = COALESCE(:avatar, avatar_url) WHERE id = :id")
                .bind("provider", provider).bind("uid", providerUserId)
                .bind("avatar", avatarUrl == null || avatarUrl.isEmpty() ? null : avatarUrl)
                .bind("id", userId).execute();
    }

    @Override
    public void markEmailVerified(Handle tx, int userId, String email) {
        tx.createUpdate("UPDATE users SET email_verified_at = :now WHERE id = :id AND LOWER(email) = LOWER(:email) AND email_verified_at IS NULL")
                .bind("now", Instant.now()).bind("id", userId).bind("email", email).execute();
    }

    @Override
    public boolean hasUsers(Handle tx) {
        return tx.createQuery("SELECT COUNT(*) as count FROM users").mapTo(Integer.class).one() > 0;
    }

    @Override
    public boolean emailExists(Handle tx, String email) {
        return findByEmail(tx, email).isPresent();
    }

    @Override
    public void setPasswordResetToken(Handle tx, int userId, String token, Instant expiresAt) {
        tx.createUpdate("UPDATE users SET password_reset_token = :token, password_reset_expires_at = :expires, password_reset_requested_at = :now WHERE id = :id")
                .bind("token", token).bind("expires", expiresAt).bind("now", Instant.now()).bind("id", userId).execute();
    }

    @Override
    public void clearPasswordResetToken(Handle tx, int userId) {
        tx.createUpdate("UPDATE users SET password_reset_token = NULL, password_reset_expires_at = NULL, password_reset_requested_at = NULL WHERE id = :id")
                .bind("id", userId).execute();
    }

    @Override
    public Optional<UserWithReset> findByPasswordResetToken(Handle tx, String token) {
        return tx.createQuery("SELECT " + User.COLUMNS + ", password_reset_token, password_reset_expires_at, password_reset_requested_at FROM users WHERE password_reset_token = :token")
                .bind("token", token).mapTo(UserWithReset.class).findFirst();
    }

    @Override
    public void updatePassword(Handle tx, int userId, String hashedPassword) {
        tx.createUpdate("UPDATE users SET password = :password WHERE id = :id")
                .bind("password", hashedPassword).bind("id", userId).execute();
    }
}
