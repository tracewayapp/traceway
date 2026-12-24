package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.oncall.OncallModels.UserContactMethod;
import com.tracewayapp.traceway.oncall.OncallModels.UserNotificationRule;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.jdbi.v3.core.Handle;

/** Contact methods and the notification rules over them, on SQLite and PostgreSQL. */
@Singleton
final class SqlContactMethodRepository implements ContactMethodRepository {
    private static final String SELECT = "SELECT id, user_id, method_type, config, enabled, verified, verification_code_hash,"
            + " verification_expires_at, verification_attempts, created_at FROM user_contact_methods ";
    private static final String RULES = "SELECT id, user_id, urgency, position, delay_minutes, contact_method_id, created_at"
            + " FROM user_notification_rules WHERE user_id = :user_id ";

    @Inject
    SqlContactMethodRepository() {
}

    @Override
    public Optional<UserContactMethod> findById(Handle tx, int id) {
        return tx.createQuery(SELECT + "WHERE id = :id").bind("id", id).mapTo(UserContactMethod.class).findFirst();
    }

    @Override
    public List<UserContactMethod> findByUser(Handle tx, int userId) {
        return tx.createQuery(SELECT + "WHERE user_id = :user_id ORDER BY created_at ASC, id ASC").bind("user_id", userId)
                .mapTo(UserContactMethod.class).list();
    }

    /** Enabled and verified: an unverified number is never paged. */
    @Override
    public List<UserContactMethod> findEnabledByUser(Handle tx, int userId) {
        return tx.createQuery(SELECT + "WHERE user_id = :user_id AND enabled = :yes AND verified = :yes"
                        + " ORDER BY created_at ASC, id ASC").bind("user_id", userId).bind("yes", true)
                .mapTo(UserContactMethod.class).list();
    }

    /** Stores a fresh hashed code and turns the method unverified with zero attempts. */
    @Override
    public void setVerification(Handle tx, int id, String codeHash, Instant expiresAt) {
        tx.createUpdate("UPDATE user_contact_methods SET verified = :no, verification_code_hash = :hash,"
                        + " verification_expires_at = :expires_at, verification_attempts = 0 WHERE id = :id")
                .bind("no", false).bind("hash", codeHash).bind("expires_at", expiresAt).bind("id", id).execute();
    }

    @Override
    public void markVerified(Handle tx, int id) {
        tx.createUpdate("UPDATE user_contact_methods SET verified = :yes, verification_code_hash = '',"
                + " verification_expires_at = NULL, verification_attempts = 0 WHERE id = :id").bind("yes", true).bind("id", id).execute();
    }

    /** Uses up one attempt; false when none is left. Guarded in SQL so concurrent requests cannot exceed the cap. */
    @Override
    public boolean incrementVerificationAttempts(Handle tx, int id, int maxAttempts) {
        return tx.createUpdate("UPDATE user_contact_methods SET verification_attempts = verification_attempts + 1"
                + " WHERE id = :id AND verification_attempts < :max").bind("id", id).bind("max", maxAttempts).execute() > 0;
    }

    @Override
    public int create(Handle tx, UserContactMethod method) {
        return Rows.insert(tx, "user_contact_methods", method);
    }

    @Override
    public void update(Handle tx, UserContactMethod method) {
        Rows.update(tx, "user_contact_methods", method);
    }

    @Override
    public void delete(Handle tx, int id) {
        tx.createUpdate("DELETE FROM user_contact_methods WHERE id = :id").bind("id", id).execute();
    }

    @Override
    public List<UserNotificationRule> findRules(Handle tx, int userId) {
        return tx.createQuery(RULES + "ORDER BY urgency ASC, position ASC, id ASC").bind("user_id", userId)
                .mapTo(UserNotificationRule.class).list();
    }

    @Override
    public List<UserNotificationRule> findRules(Handle tx, int userId, String urgency) {
        return tx.createQuery(RULES + "AND urgency = :urgency ORDER BY position ASC, id ASC").bind("user_id", userId)
                .bind("urgency", urgency).mapTo(UserNotificationRule.class).list();
    }

    @Override
    public void replaceRules(Handle tx, int userId, List<UserNotificationRule> rules) {
        tx.createUpdate("DELETE FROM user_notification_rules WHERE user_id = :user_id").bind("user_id", userId).execute();
        for (UserNotificationRule rule : rules) {
            Rows.insert(tx, "user_notification_rules", rule);
        }
    }
}
