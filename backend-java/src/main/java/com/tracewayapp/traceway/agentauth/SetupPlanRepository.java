package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.accounts.AuthTokens;
import com.tracewayapp.traceway.db.Repositories;
import org.jdbi.v3.core.Handle;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/** {@code transactional.SetupPlanRepository}: proposals of a setup agent, decided once by a member. */
interface SetupPlanRepository {
    static SetupPlanRepository get() {
        return Repositories.get(SetupPlanRepository.class);
    }

    /** Stores a pending plan in place of any earlier one of this user and organization. */
    void replace(Handle tx, String id, int userId, int organizationId, String payload);

    Optional<SetupPlanRow> findLatest(Handle tx, int userId, int organizationId);

    /** The organization's newest pending plan, else its newest decided one. */
    Optional<SetupPlanRow> findReviewable(Handle tx, int organizationId);

    Optional<SetupPlanRow> findById(Handle tx, String id);

    /** 0 when the plan was no longer pending. */
    int decide(Handle tx, String id, String status, String rejectReason, String result, int decidedBy, Instant decidedAt);

    /** Drops plans decided over 7 days ago and ones left pending for over a day. */
    int pruneOld(Handle tx, Instant now);

    /** {@code shared.SetupPlanRow}. */
    record SetupPlanRow(String id, int organizationId, String email, String payload, String status, String rejectReason,
                        String result, Instant createdAt) {}

    /** SQLite and PostgreSQL. */
    final class Sql implements SetupPlanRepository {
        private static final String SELECT = """
                SELECT p.id, p.organization_id, u.email, p.payload, p.status, COALESCE(p.reject_reason, '') AS reject_reason,
                       COALESCE(p.result, '') AS result, CAST(p.created_at AS TEXT) AS created_at
                FROM setup_plans p
                JOIN users u ON u.id = p.user_id
                """;

        @Override
        public void replace(Handle tx, String id, int userId, int organizationId, String payload) {
            tx.createUpdate("DELETE FROM setup_plans WHERE user_id = :user_id AND organization_id = :org_id")
                    .bind("user_id", userId).bind("org_id", organizationId).execute();
            tx.createUpdate("""
                            INSERT INTO setup_plans (id, user_id, organization_id, payload, status, created_at)
                            VALUES (:id, :user_id, :org_id, :payload, 'pending', :created_at)""")
                    .bind("id", id).bind("user_id", userId).bind("org_id", organizationId).bind("payload", payload)
                    .bind("created_at", AuthTokens.formatTime(Instant.now())).execute();
        }

        @Override
        public Optional<SetupPlanRow> findLatest(Handle tx, int userId, int organizationId) {
            return tx.createQuery(SELECT + "WHERE p.user_id = :user_id AND p.organization_id = :org_id ORDER BY p.created_at DESC LIMIT 1")
                    .bind("user_id", userId).bind("org_id", organizationId).mapTo(SetupPlanRow.class).findFirst();
        }

        @Override
        public Optional<SetupPlanRow> findReviewable(Handle tx, int organizationId) {
            return tx.createQuery(SELECT + """
                            WHERE p.organization_id = :org_id
                            ORDER BY CASE WHEN p.status = 'pending' THEN 0 ELSE 1 END, p.created_at DESC LIMIT 1""")
                    .bind("org_id", organizationId).mapTo(SetupPlanRow.class).findFirst();
        }

        @Override
        public Optional<SetupPlanRow> findById(Handle tx, String id) {
            return tx.createQuery(SELECT + "WHERE p.id = :id").bind("id", id).mapTo(SetupPlanRow.class).findFirst();
        }

        @Override
        public int decide(Handle tx, String id, String status, String rejectReason, String result, int decidedBy, Instant decidedAt) {
            return tx.createUpdate("""
                            UPDATE setup_plans
                            SET status = :status, reject_reason = :reason, result = :result, decided_at = :decided_at, decided_by = :decided_by
                            WHERE id = :id AND status = 'pending'""")
                    .bind("status", status).bind("reason", rejectReason).bind("result", result)
                    .bind("decided_at", AuthTokens.formatTime(decidedAt)).bind("decided_by", decidedBy).bind("id", id).execute();
        }

        @Override
        public int pruneOld(Handle tx, Instant now) {
            return tx.createUpdate("""
                            DELETE FROM setup_plans
                            WHERE (status <> 'pending' AND decided_at < :decided_cutoff)
                               OR (status = 'pending' AND created_at < :pending_cutoff)""")
                    .bind("decided_cutoff", AuthTokens.formatTime(now.minus(Duration.ofDays(7))))
                    .bind("pending_cutoff", AuthTokens.formatTime(now.minus(Duration.ofDays(1)))).execute();
        }
    }
}
