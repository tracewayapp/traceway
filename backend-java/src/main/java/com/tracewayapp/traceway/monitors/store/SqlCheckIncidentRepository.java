package com.tracewayapp.traceway.monitors.store;

import com.tracewayapp.traceway.db.Like;
import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.monitors.model.CheckIncident;
import com.tracewayapp.traceway.monitors.model.OrgIncident;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.statement.SqlStatement;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Incidents in SQLite or PostgreSQL. */
@Singleton
public final class SqlCheckIncidentRepository implements CheckIncidentRepository {
    private static final String COLUMNS = "i.id, i.check_id, i.project_id, i.status_page_id, i.title, i.started_at, i.resolved_at, i.error_message";
    private static final String JOINS = " FROM check_incidents i LEFT JOIN synthetic_checks c ON c.id = i.check_id "
            + "LEFT JOIN projects p ON p.id = c.project_id LEFT JOIN status_pages sp ON sp.id = i.status_page_id WHERE ";
    private static final String SELECT = "SELECT " + COLUMNS + " FROM check_incidents i WHERE ";
    private static final String SELECT_NAMED = "SELECT " + COLUMNS + ", c.name AS check_name, sp.name AS status_page_name" + JOINS;
    private static final String NEWEST_FIRST = " ORDER BY i.started_at DESC, i.id DESC";
    private static final String IN_ORGANIZATION = "(p.organization_id = :organization_id OR sp.organization_id = :organization_id)";
    private static final String ONGOING_SINCE = " AND (i.resolved_at IS NULL OR i.resolved_at >= :since)";

    @Inject
    SqlCheckIncidentRepository() {
}

    @Override
    public int open(Handle tx, CheckIncident incident) {
        return Rows.insert(tx, "check_incidents", incident);
    }

    @Override
    public Optional<CheckIncident> findOpenByCheck(Handle tx, int checkId) {
        return tx.createQuery(SELECT + "i.check_id = :check_id AND i.resolved_at IS NULL" + NEWEST_FIRST + " LIMIT 1")
                .bind("check_id", checkId).mapTo(CheckIncident.class).findFirst();
    }

    @Override
    public void resolve(Handle tx, int id, Instant resolvedAt) {
        tx.createUpdate("UPDATE check_incidents SET resolved_at = :resolved_at WHERE id = :id AND resolved_at IS NULL")
                .bind("resolved_at", resolvedAt).bind("id", id).execute();
    }

    @Override
    public List<CheckIncident> findRecentByCheck(Handle tx, int checkId, int limit) {
        return tx.createQuery(SELECT + "i.check_id = :check_id" + NEWEST_FIRST + " LIMIT :limit")
                .bind("check_id", checkId).bind("limit", limit).mapTo(CheckIncident.class).list();
    }

    @Override
    public List<CheckIncident> findByCheckSince(Handle tx, int checkId, Instant since) {
        return tx.createQuery(SELECT + "i.check_id = :check_id" + ONGOING_SINCE + NEWEST_FIRST)
                .bind("check_id", checkId).bind("since", since).mapTo(CheckIncident.class).list();
    }

    @Override
    public List<CheckIncident> findByStatusPageSince(Handle tx, int statusPageId, Instant since) {
        return tx.createQuery(SELECT + "i.status_page_id = :status_page_id" + ONGOING_SINCE + NEWEST_FIRST)
                .bind("status_page_id", statusPageId).bind("since", since).mapTo(CheckIncident.class).list();
    }

    @Override
    public Optional<CheckIncident> findByIdInOrganization(Handle tx, int id, int organizationId) {
        return tx.createQuery("SELECT " + COLUMNS + JOINS + "i.id = :id AND " + IN_ORGANIZATION)
                .bind("id", id).bind("organization_id", organizationId).mapTo(CheckIncident.class).findFirst();
    }

    @Override
    public List<OrgIncident> findRecentByOrganization(Handle tx, int organizationId, Instant since, int limit) {
        return tx.createQuery(SELECT_NAMED + IN_ORGANIZATION + ONGOING_SINCE + NEWEST_FIRST + " LIMIT :limit")
                .bind("organization_id", organizationId).bind("since", since).bind("limit", limit)
                .mapTo(OrgIncident.class).list();
    }

    private static String onStatusPage(List<Integer> checkIds) {
        return checkIds.isEmpty() ? "i.status_page_id = :status_page_id"
                : "(i.status_page_id = :status_page_id OR i.check_id IN (<check_ids>))";
    }

    private static <S extends SqlStatement<S>> S bindStatusPage(S statement, int statusPageId, List<Integer> checkIds) {
        statement.bind("status_page_id", statusPageId);
        return checkIds.isEmpty() ? statement : statement.bindList("check_ids", checkIds);
    }

    @Override
    public List<OrgIncident> findByStatusPage(Handle tx, int statusPageId, List<Integer> checkIds, int limit, long offset) {
        return bindStatusPage(tx.createQuery(SELECT_NAMED + onStatusPage(checkIds) + NEWEST_FIRST + " LIMIT :limit OFFSET :offset"),
                statusPageId, checkIds).bind("limit", limit).bind("offset", offset).mapTo(OrgIncident.class).list();
    }

    @Override
    public int countByStatusPage(Handle tx, int statusPageId, List<Integer> checkIds) {
        return bindStatusPage(tx.createQuery("SELECT COUNT(*) FROM check_incidents i WHERE " + onStatusPage(checkIds)),
                statusPageId, checkIds).mapTo(Integer.class).one();
    }

    private static String matching(Filter filter) {
        String condition = IN_ORGANIZATION;
        if (filter.from() != null) {
            condition += " AND (i.resolved_at IS NULL OR i.resolved_at >= :from)";
        }
        if (filter.to() != null) {
            condition += " AND i.started_at <= :to";
        }
        if (!filter.search().isEmpty()) {
            condition += """
                     AND (LOWER(i.title) LIKE :search ESCAPE '!' OR LOWER(c.name) LIKE :search ESCAPE '!' \
                    OR LOWER(sp.name) LIKE :search ESCAPE '!' OR LOWER(i.error_message) LIKE :search ESCAPE '!')""";
        }
        return condition;
    }

    private static <S extends SqlStatement<S>> S bindFilter(S statement, Filter filter) {
        statement.bind("organization_id", filter.organizationId());
        if (filter.from() != null) {
            statement.bind("from", filter.from());
        }
        if (filter.to() != null) {
            statement.bind("to", filter.to());
        }
        if (!filter.search().isEmpty()) {
            statement.bind("search", Like.contains(filter.search()));
        }
        return statement;
    }

    @Override
    public List<OrgIncident> findByOrganization(Handle tx, Filter filter, int limit, long offset) {
        return bindFilter(tx.createQuery(SELECT_NAMED + matching(filter) + NEWEST_FIRST + " LIMIT :limit OFFSET :offset"), filter)
                .bind("limit", limit).bind("offset", offset).mapTo(OrgIncident.class).list();
    }

    @Override
    public int countByOrganization(Handle tx, Filter filter) {
        return bindFilter(tx.createQuery("SELECT COUNT(*)" + JOINS + matching(filter)), filter).mapTo(Integer.class).one();
    }

    @Override
    public void updateTitle(Handle tx, int id, String title) {
        tx.createUpdate("UPDATE check_incidents SET title = :title WHERE id = :id").bind("title", title).bind("id", id).execute();
    }

    @Override
    public void updateManualTimes(Handle tx, int id, Instant startedAt, Instant resolvedAt) {
        tx.createUpdate("UPDATE check_incidents SET started_at = :started_at, resolved_at = :resolved_at "
                        + "WHERE id = :id AND status_page_id IS NOT NULL")
                .bind("started_at", startedAt).bindByType("resolved_at", resolvedAt, Instant.class).bind("id", id).execute();
    }

    @Override
    public void resolveManual(Handle tx, int id, Instant resolvedAt) {
        tx.createUpdate("UPDATE check_incidents SET resolved_at = :resolved_at "
                        + "WHERE id = :id AND status_page_id IS NOT NULL AND resolved_at IS NULL")
                .bind("resolved_at", resolvedAt).bind("id", id).execute();
    }

    @Override
    public void deleteManual(Handle tx, int id) {
        tx.createUpdate("DELETE FROM check_incidents WHERE id = :id AND status_page_id IS NOT NULL").bind("id", id).execute();
    }
}
