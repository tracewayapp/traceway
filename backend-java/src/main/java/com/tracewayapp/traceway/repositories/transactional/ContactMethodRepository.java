package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.models.oncall.UserContactMethod;
import com.tracewayapp.traceway.models.oncall.UserNotificationRule;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Contact methods and the notification rules over them. */
@Repository
public class ContactMethodRepository {
    private static final String SELECT = "SELECT id, user_id, method_type, config, enabled, verified, verification_code_hash,"
            + " verification_expires_at, verification_attempts, created_at FROM user_contact_methods ";
    private static final String RULES = "SELECT id, user_id, urgency, position, delay_minutes, contact_method_id, created_at"
            + " FROM user_notification_rules WHERE user_id = :user_id ";

    private final JdbcClient jdbc;

    ContactMethodRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<UserContactMethod> findById(int id) {
        return jdbc.sql(SELECT + "WHERE id = :id").param("id", id).query(UserContactMethod.class).optional();
    }

    public List<UserContactMethod> findByUser(int userId) {
        return jdbc.sql(SELECT + "WHERE user_id = :user_id ORDER BY created_at ASC, id ASC").param("user_id", userId)
                .query(UserContactMethod.class).list();
    }

    /** Enabled and verified: an unverified number is never paged. */
    public List<UserContactMethod> findEnabledByUser(int userId) {
        return jdbc.sql(SELECT + "WHERE user_id = :user_id AND enabled = :yes AND verified = :yes"
                        + " ORDER BY created_at ASC, id ASC").param("user_id", userId).param("yes", true)
                .query(UserContactMethod.class).list();
    }

    /** Stores a fresh hashed code and turns the method unverified with zero attempts. */
    public void setVerification(int id, String codeHash, Instant expiresAt) {
        jdbc.sql("UPDATE user_contact_methods SET verified = :no, verification_code_hash = :hash,"
                        + " verification_expires_at = :expires_at, verification_attempts = 0 WHERE id = :id")
                .param("no", false).param("hash", codeHash).param("expires_at", expiresAt).param("id", id).update();
    }

    public void markVerified(int id) {
        jdbc.sql("UPDATE user_contact_methods SET verified = :yes, verification_code_hash = '',"
                + " verification_expires_at = NULL, verification_attempts = 0 WHERE id = :id")
                .param("yes", true).param("id", id).update();
    }

    /** Uses up one attempt; false when none is left. Guarded in SQL so concurrent requests cannot exceed the cap. */
    public boolean incrementVerificationAttempts(int id, int maxAttempts) {
        return jdbc.sql("UPDATE user_contact_methods SET verification_attempts = verification_attempts + 1"
                + " WHERE id = :id AND verification_attempts < :max").param("id", id).param("max", maxAttempts).update() > 0;
    }

    public int create(UserContactMethod method) {
        return Rows.insert(jdbc, "user_contact_methods", method);
    }

    public void update(UserContactMethod method) {
        Rows.update(jdbc, "user_contact_methods", method);
    }

    public void delete(int id) {
        jdbc.sql("DELETE FROM user_contact_methods WHERE id = :id").param("id", id).update();
    }

    public List<UserNotificationRule> findRules(int userId) {
        return jdbc.sql(RULES + "ORDER BY urgency ASC, position ASC, id ASC").param("user_id", userId)
                .query(UserNotificationRule.class).list();
    }

    public List<UserNotificationRule> findRules(int userId, String urgency) {
        return jdbc.sql(RULES + "AND urgency = :urgency ORDER BY position ASC, id ASC").param("user_id", userId)
                .param("urgency", urgency).query(UserNotificationRule.class).list();
    }

    public void replaceRules(int userId, List<UserNotificationRule> rules) {
        jdbc.sql("DELETE FROM user_notification_rules WHERE user_id = :user_id").param("user_id", userId).update();
        for (UserNotificationRule rule : rules) {
            Rows.insert(jdbc, "user_notification_rules", rule);
        }
    }
}
