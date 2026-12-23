package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.oncall.OncallModels.UserContactMethod;
import com.tracewayapp.traceway.oncall.OncallModels.UserNotificationRule;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.jdbi.v3.core.Handle;

public interface ContactMethodRepository {
    static ContactMethodRepository get() {
        return Repositories.get(ContactMethodRepository.class);
    }

    Optional<UserContactMethod> findById(Handle tx, int id);

    List<UserContactMethod> findByUser(Handle tx, int userId);

    /** Enabled and verified: an unverified number is never paged. */
    List<UserContactMethod> findEnabledByUser(Handle tx, int userId);

    /** Stores a fresh hashed code and turns the method unverified with zero attempts. */
    void setVerification(Handle tx, int id, String codeHash, Instant expiresAt);

    void markVerified(Handle tx, int id);

    /** Uses up one attempt; false when none is left. Guarded in SQL so concurrent requests cannot exceed the cap. */
    boolean incrementVerificationAttempts(Handle tx, int id, int maxAttempts);

    int create(Handle tx, UserContactMethod method);

    void update(Handle tx, UserContactMethod method);

    void delete(Handle tx, int id);

    List<UserNotificationRule> findRules(Handle tx, int userId);

    List<UserNotificationRule> findRules(Handle tx, int userId, String urgency);

    void replaceRules(Handle tx, int userId, List<UserNotificationRule> rules);
}
