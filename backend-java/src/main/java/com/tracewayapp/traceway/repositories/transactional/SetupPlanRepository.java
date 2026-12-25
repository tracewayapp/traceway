package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.models.setup.StoredSetupPlan;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Proposals of a setup agent, decided once by a member. */
@Repository
public class SetupPlanRepository {
    private static final String SELECT = """
            SELECT p.id, p.organization_id, u.email, p.payload, p.status, COALESCE(p.reject_reason, '') AS reject_reason,
                   COALESCE(p.result, '') AS result, CAST(p.created_at AS TEXT) AS created_at
            FROM setup_plans p
            JOIN users u ON u.id = p.user_id
            """;

    private final JdbcClient jdbc;

    SetupPlanRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Stores a pending plan in place of any earlier one of this user and organization. */
    public void replace(String id, int userId, int organizationId, String payload) {
        jdbc.sql("DELETE FROM setup_plans WHERE user_id = :user_id AND organization_id = :org_id")
                .param("user_id", userId).param("org_id", organizationId).update();
        jdbc.sql("""
                INSERT INTO setup_plans (id, user_id, organization_id, payload, status, created_at)
                VALUES (:id, :user_id, :org_id, :payload, 'pending', :created_at)""")
                .param("id", id).param("user_id", userId).param("org_id", organizationId).param("payload", payload)
                .param("created_at", SqlTimes.fixedNano(Instant.now())).update();
    }

    public Optional<StoredSetupPlan> findLatest(int userId, int organizationId) {
        return jdbc.sql(SELECT + "WHERE p.user_id = :user_id AND p.organization_id = :org_id ORDER BY p.created_at DESC LIMIT 1")
                .param("user_id", userId).param("org_id", organizationId).query(StoredSetupPlan.class).optional();
    }

    /** The organization's newest pending plan, else its newest decided one. */
    public Optional<StoredSetupPlan> findReviewable(int organizationId) {
        return jdbc.sql(SELECT + """
                WHERE p.organization_id = :org_id
                ORDER BY CASE WHEN p.status = 'pending' THEN 0 ELSE 1 END, p.created_at DESC LIMIT 1""")
                .param("org_id", organizationId).query(StoredSetupPlan.class).optional();
    }

    public Optional<StoredSetupPlan> findById(String id) {
        return jdbc.sql(SELECT + "WHERE p.id = :id").param("id", id).query(StoredSetupPlan.class).optional();
    }

    /** 0 when the plan was no longer pending. */
    public int decide(String id, String status, String rejectReason, String result, int decidedBy, Instant decidedAt) {
        return jdbc.sql("""
                UPDATE setup_plans
                SET status = :status, reject_reason = :reason, result = :result, decided_at = :decided_at, decided_by = :decided_by
                WHERE id = :id AND status = 'pending'""")
                .param("status", status).param("reason", rejectReason).param("result", result)
                .param("decided_at", SqlTimes.fixedNano(decidedAt)).param("decided_by", decidedBy).param("id", id).update();
    }

    /** Drops plans decided over 7 days ago and ones left pending for over a day. */
    public int pruneOld(Instant now) {
        return jdbc.sql("""
                DELETE FROM setup_plans
                WHERE (status <> 'pending' AND decided_at < :decided_cutoff)
                   OR (status = 'pending' AND created_at < :pending_cutoff)""")
                .param("decided_cutoff", SqlTimes.fixedNano(now.minus(Duration.ofDays(7))))
                .param("pending_cutoff", SqlTimes.fixedNano(now.minus(Duration.ofDays(1)))).update();
    }
}
