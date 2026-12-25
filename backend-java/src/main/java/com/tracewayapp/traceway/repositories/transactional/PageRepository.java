package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Like;
import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.models.oncall.Page;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;
import org.springframework.stereotype.Repository;

/** On-call pages. */
@Repository
public class PageRepository {
    private static final String SELECT = "SELECT id, organization_id, project_id, policy_id, policy_snapshot, rule_id,"
            + " rule_name, rule_type, subject, body, url, severity, urgency, status, dedup_key, event_count, last_event_at,"
            + " escalation_level, repeat_iteration, next_escalation_at, last_escalated_at, acknowledged_by, acknowledged_via,"
            + " acknowledged_at, resolved_by, resolved_at, created_at, updated_at FROM pages ";
    private static final String DUE = "status = 'open' AND next_escalation_at IS NOT NULL AND next_escalation_at <= :now";

    private final JdbcClient jdbc;

    PageRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Page> findById(int id) {
        return jdbc.sql(SELECT + "WHERE id = :id").param("id", id).query(Page.class).optional();
    }

    public Optional<Page> findUnresolvedByDedupKey(String dedupKey) {
        return jdbc.sql(SELECT + "WHERE dedup_key = :key AND status <> 'resolved'").param("key", dedupKey)
                .query(Page.class).optional();
    }

    public void bumpEvent(int id, Instant now) {
        jdbc.sql("UPDATE pages SET event_count = event_count + 1, last_event_at = :now, updated_at = :now WHERE id = :id")
                .param("now", now).param("id", id).update();
    }

    /** The page only while it is still due: skips one acknowledged, resolved or claimed since the due list was read. */
    public Optional<Page> findDueById(int id, Instant now) {
        return jdbc.sql(SELECT + "WHERE id = :id AND " + DUE).param("id", id).param("now", now).query(Page.class).optional();
    }

    public List<Page> findDue(Instant now) {
        return jdbc.sql(SELECT + "WHERE " + DUE + " ORDER BY next_escalation_at ASC, id ASC").param("now", now)
                .query(Page.class).list();
    }

    /** New-error and regression pages carry the hash after the {@code ruleId|} prefix, so the suffix match is exact. */
    public List<Page> findUnresolvedByIssueHash(UUID projectId, String hash) {
        return jdbc.sql(SELECT + "WHERE project_id = :project_id AND status <> 'resolved'"
                        + " AND (rule_type = 'new_error' OR rule_type = 'error_regression') AND dedup_key LIKE ('%|' || :hash)")
                .param("project_id", projectId).param("hash", hash).query(Page.class).list();
    }

    public List<Page> findByProject(UUID projectId, String status, int limit, long offset) {
        return jdbc.sql(SELECT + "WHERE project_id = :project_id AND (" + condition(status)
                        + ") ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset")
                .param("project_id", projectId).param("limit", limit).param("offset", offset).query(Page.class).list();
    }

    public int countByProject(UUID projectId, String status) {
        return jdbc.sql("SELECT COUNT(*) FROM pages WHERE project_id = :project_id AND (" + condition(status) + ")")
                .param("project_id", projectId).query(Integer.class).single();
    }

    /** @param status {@code open}, {@code acknowledged}, {@code resolved}, {@code active} or anything else for all */
    public List<Page> findByOrganization(int organizationId, String status, String search, Instant from,
                                         Instant to, int limit, long offset) {
        return filtered(SELECT, " ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset", organizationId, status,
                search, from, to).param("limit", limit).param("offset", offset).query(Page.class).list();
    }

    public int countByOrganization(int organizationId, String status, String search, Instant from, Instant to) {
        return filtered("SELECT COUNT(*) FROM pages ", "", organizationId, status, search, from, to)
                .query(Integer.class).single();
    }

    private StatementSpec filtered(String select, String tail, int organizationId, String status, String search,
                                  Instant from, Instant to) {
        String where = "WHERE organization_id = :organization_id AND (" + condition(status) + ")"
                + (from == null ? "" : " AND created_at >= :from") + (to == null ? "" : " AND created_at <= :to")
                + (search.isEmpty() ? "" : " AND (LOWER(subject) LIKE :search" + Like.ESCAPE
                        + " OR LOWER(rule_name) LIKE :search" + Like.ESCAPE + ")");
        StatementSpec q = jdbc.sql(select + where + tail).param("organization_id", organizationId);
        if (from != null) {
            q.param("from", from);
        }
        if (to != null) {
            q.param("to", to);
        }
        if (!search.isEmpty()) {
            q.param("search", Like.contains(search));
        }
        return q;
    }

    private static String condition(String status) {
        return switch (status) {
            case Page.OPEN, Page.ACKNOWLEDGED, Page.RESOLVED -> "status = '" + status + "'";
            case Page.ACTIVE -> "status = 'open' OR status = 'acknowledged'";
            default -> "1 = 1";
        };
    }

    public int create(Page page) {
        return Rows.insert(jdbc, "pages", page);
    }

    /**
     * Advances the escalation clock. False when the page is no longer open; the caller must then roll the claim back,
     * because the deliveries it inserted were invisible to the acknowledge's cancel.
     */
    public boolean updateEscalationState(int id, int level, int iteration, Instant nextEscalationAt, Instant now) {
        return jdbc.sql("UPDATE pages SET escalation_level = :level, repeat_iteration = :iteration,"
                        + " next_escalation_at = :next_at, last_escalated_at = :now, updated_at = :now"
                        + " WHERE id = :id AND status = 'open'")
                .param("level", level).param("iteration", iteration).param("next_at", nextEscalationAt).param("now", now)
                .param("id", id).update() > 0;
    }

    /** open to acknowledged; false when the page was not open. {@code userId} null is an anonymous link. */
    public boolean acknowledge(int id, Integer userId, String via, Instant now) {
        return jdbc.sql("UPDATE pages SET status = 'acknowledged', acknowledged_by = :user_id, acknowledged_via = :via,"
                        + " acknowledged_at = :now, next_escalation_at = NULL, updated_at = :now"
                        + " WHERE id = :id AND status = 'open'")
                .param("user_id", userId).param("via", via).param("now", now).param("id", id).update() > 0;
    }

    /** open or acknowledged to resolved; false when already resolved. {@code userId} null is the system. */
    public boolean resolve(int id, Integer userId, Instant now) {
        return jdbc.sql("UPDATE pages SET status = 'resolved', resolved_by = :user_id, resolved_at = :now,"
                        + " next_escalation_at = NULL, updated_at = :now WHERE id = :id AND status <> 'resolved'")
                .param("user_id", userId).param("now", now).param("id", id).update() > 0;
    }
}
