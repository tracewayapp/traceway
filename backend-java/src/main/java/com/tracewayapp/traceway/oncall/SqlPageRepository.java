package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.db.Like;
import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.oncall.OncallModels.Page;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.statement.Query;

/** SQLite and PostgreSQL. */
@Singleton
final class SqlPageRepository implements PageRepository {
    private static final String SELECT = "SELECT id, organization_id, project_id, policy_id, policy_snapshot, rule_id,"
            + " rule_name, rule_type, subject, body, url, severity, urgency, status, dedup_key, event_count, last_event_at,"
            + " escalation_level, repeat_iteration, next_escalation_at, last_escalated_at, acknowledged_by, acknowledged_via,"
            + " acknowledged_at, resolved_by, resolved_at, created_at, updated_at FROM pages ";
    private static final String DUE = "status = 'open' AND next_escalation_at IS NOT NULL AND next_escalation_at <= :now";

    @Inject
    SqlPageRepository() {
}

    @Override
    public Optional<Page> findById(Handle tx, int id) {
        return tx.createQuery(SELECT + "WHERE id = :id").bind("id", id).mapTo(Page.class).findFirst();
    }

    @Override
    public Optional<Page> findUnresolvedByDedupKey(Handle tx, String dedupKey) {
        return tx.createQuery(SELECT + "WHERE dedup_key = :key AND status <> 'resolved'").bind("key", dedupKey)
                .mapTo(Page.class).findFirst();
    }

    @Override
    public void bumpEvent(Handle tx, int id, Instant now) {
        tx.createUpdate("UPDATE pages SET event_count = event_count + 1, last_event_at = :now, updated_at = :now WHERE id = :id")
                .bind("now", now).bind("id", id).execute();
    }

    /** The page only while it is still due: skips one acknowledged, resolved or claimed since the due list was read. */
    @Override
    public Optional<Page> findDueById(Handle tx, int id, Instant now) {
        return tx.createQuery(SELECT + "WHERE id = :id AND " + DUE).bind("id", id).bind("now", now).mapTo(Page.class).findFirst();
    }

    @Override
    public List<Page> findDue(Handle tx, Instant now) {
        return tx.createQuery(SELECT + "WHERE " + DUE + " ORDER BY next_escalation_at ASC, id ASC").bind("now", now)
                .mapTo(Page.class).list();
    }

    /** New-error and regression pages carry the hash after the {@code ruleId|} prefix, so the suffix match is exact. */
    @Override
    public List<Page> findUnresolvedByIssueHash(Handle tx, UUID projectId, String hash) {
        return tx.createQuery(SELECT + "WHERE project_id = :project_id AND status <> 'resolved'"
                        + " AND (rule_type = 'new_error' OR rule_type = 'error_regression') AND dedup_key LIKE ('%|' || :hash)")
                .bind("project_id", projectId).bind("hash", hash).mapTo(Page.class).list();
    }

    @Override
    public List<Page> findByProject(Handle tx, UUID projectId, String status, int limit, long offset) {
        return tx.createQuery(SELECT + "WHERE project_id = :project_id AND (" + condition(status)
                        + ") ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset")
                .bind("project_id", projectId).bind("limit", limit).bind("offset", offset).mapTo(Page.class).list();
    }

    @Override
    public int countByProject(Handle tx, UUID projectId, String status) {
        return tx.createQuery("SELECT COUNT(*) FROM pages WHERE project_id = :project_id AND (" + condition(status) + ")")
                .bind("project_id", projectId).mapTo(Integer.class).one();
    }

    /** @param status {@code open}, {@code acknowledged}, {@code resolved}, {@code active} or anything else for all */
    @Override
    public List<Page> findByOrganization(Handle tx, int organizationId, String status, String search, Instant from,
                                         Instant to, int limit, long offset) {
        return filtered(tx, SELECT, " ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset", organizationId, status,
                search, from, to).bind("limit", limit).bind("offset", offset).mapTo(Page.class).list();
    }

    @Override
    public int countByOrganization(Handle tx, int organizationId, String status, String search, Instant from, Instant to) {
        return filtered(tx, "SELECT COUNT(*) FROM pages ", "", organizationId, status, search, from, to)
                .mapTo(Integer.class).one();
    }

    private static Query filtered(Handle tx, String select, String tail, int organizationId, String status, String search,
                                  Instant from, Instant to) {
        String where = "WHERE organization_id = :organization_id AND (" + condition(status) + ")"
                + (from == null ? "" : " AND created_at >= :from") + (to == null ? "" : " AND created_at <= :to")
                + (search.isEmpty() ? "" : " AND (LOWER(subject) LIKE :search" + Like.ESCAPE + " OR LOWER(rule_name) LIKE :search" + Like.ESCAPE + ")");
        Query q = tx.createQuery(select + where + tail).bind("organization_id", organizationId);
        if (from != null) {
            q.bind("from", from);
        }
        if (to != null) {
            q.bind("to", to);
        }
        if (!search.isEmpty()) {
            q.bind("search", Like.contains(search));
        }
        return q;
    }

    private static String condition(String status) {
        return switch (status) {
            case "open", "acknowledged", "resolved" -> "status = '" + status + "'";
            case "active" -> "status = 'open' OR status = 'acknowledged'";
            default -> "1 = 1";
        };
    }

    @Override
    public int create(Handle tx, Page page) {
        return Rows.insert(tx, "pages", page);
    }

    /**
     * Advances the escalation clock. False when the page is no longer open; the caller must then roll the claim back,
     * because the deliveries it inserted were invisible to the acknowledge's cancel.
     */
    @Override
    public boolean updateEscalationState(Handle tx, int id, int level, int iteration, Instant nextEscalationAt, Instant now) {
        return tx.createUpdate("UPDATE pages SET escalation_level = :level, repeat_iteration = :iteration,"
                        + " next_escalation_at = :next_at, last_escalated_at = :now, updated_at = :now WHERE id = :id AND status = 'open'")
                .bind("level", level).bind("iteration", iteration).bind("next_at", nextEscalationAt).bind("now", now)
                .bind("id", id).execute() > 0;
    }

    /** open to acknowledged; false when the page was not open. {@code userId} null is an anonymous link. */
    @Override
    public boolean acknowledge(Handle tx, int id, Integer userId, String via, Instant now) {
        return tx.createUpdate("UPDATE pages SET status = 'acknowledged', acknowledged_by = :user_id, acknowledged_via = :via,"
                        + " acknowledged_at = :now, next_escalation_at = NULL, updated_at = :now WHERE id = :id AND status = 'open'")
                .bind("user_id", userId).bind("via", via).bind("now", now).bind("id", id).execute() > 0;
    }

    /** open or acknowledged to resolved; false when already resolved. {@code userId} null is the system. */
    @Override
    public boolean resolve(Handle tx, int id, Integer userId, Instant now) {
        return tx.createUpdate("UPDATE pages SET status = 'resolved', resolved_by = :user_id, resolved_at = :now,"
                        + " next_escalation_at = NULL, updated_at = :now WHERE id = :id AND status <> 'resolved'")
                .bind("user_id", userId).bind("now", now).bind("id", id).execute() > 0;
    }
}
