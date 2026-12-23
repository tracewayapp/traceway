package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.accounts.Models.User;
import com.tracewayapp.traceway.accounts.Models.UserWithReset;
import com.tracewayapp.traceway.db.Repositories;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.Optional;

/** {@code transactional.UserRepository}. */
public interface UserRepository {
    static UserRepository get() {
        return Repositories.get(UserRepository.class);
    }

    Optional<User> findByEmail(Handle tx, String email);

    Optional<User> findByEmailIgnoreCase(Handle tx, String email);

    Optional<User> findById(Handle tx, int id);

    Optional<User> findByOAuth(Handle tx, String provider, String providerUserId);

    User create(Handle tx, String email, String name, String hashedPassword);

    User createOAuth(Handle tx, String email, String name, String provider, String providerUserId, String avatarUrl);

    void linkOAuth(Handle tx, int userId, String provider, String providerUserId, String avatarUrl);

    /** Records a proof of the address; ignored for any other address or when already verified. */
    void markEmailVerified(Handle tx, int userId, String email);

    boolean hasUsers(Handle tx);

    boolean emailExists(Handle tx, String email);

    void setPasswordResetToken(Handle tx, int userId, String token, Instant expiresAt);

    void clearPasswordResetToken(Handle tx, int userId);

    Optional<UserWithReset> findByPasswordResetToken(Handle tx, String token);

    void updatePassword(Handle tx, int userId, String hashedPassword);
}
