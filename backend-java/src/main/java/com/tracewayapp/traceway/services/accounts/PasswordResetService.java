package com.tracewayapp.traceway.services.accounts;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.dto.accounts.PasswordResetTokenResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import com.tracewayapp.traceway.security.Passwords;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** A new password for whoever can read the mail of an account. */
@Service
public class PasswordResetService {
    private static final Duration LINK_LIFETIME = Duration.ofHours(1);

    private final UserRepository userRepository;
    private final AccountEmails accountEmails;
    private final Db db;

    PasswordResetService(UserRepository userRepository, AccountEmails accountEmails, Db db) {
        this.userRepository = userRepository;
        this.accountEmails = accountEmails;
        this.db = db;
    }

    /** Sends a link to the address, if there is an account. The client is not told whether there is. */
    @Transactional
    public void request(String email) {
        userRepository.findByEmail(email).ifPresent(user -> {
            String token = UUID.randomUUID().toString();
            userRepository.setPasswordResetToken(user.id(), token, Instant.now().plus(LINK_LIFETIME));
            accountEmails.sendPasswordReset(user.email(), token);
        });
    }

    public PasswordResetTokenResponse check(String token) {
        return holder(token).map(user -> new PasswordResetTokenResponse(true, user.email()))
                .orElse(PasswordResetTokenResponse.INVALID);
    }

    public void reset(String token, String password) {
        requireHolder(token);
        String hash = Passwords.hash(password);
        db.transaction(() -> {
            // The link works once, and may have been used while the password was hashed.
            userRepository.resetPassword(requireHolder(token).id(), hash);
            return null;
        });
    }

    private User requireHolder(String token) {
        return holder(token).orElseThrow(() -> ApiException.badRequest("Invalid or expired reset token"));
    }

    /** The account a link that still works was sent to. */
    private Optional<User> holder(String token) {
        return userRepository.findByPasswordResetToken(token, Instant.now());
    }
}
