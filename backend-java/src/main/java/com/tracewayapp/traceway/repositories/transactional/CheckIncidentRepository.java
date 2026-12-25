package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Like;
import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.models.synthetics.CheckIncident;
import com.tracewayapp.traceway.models.synthetics.OrgIncident;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;
import org.springframework.stereotype.Repository;

/** Incidents in SQLite or PostgreSQL. */
@Repository
public class CheckIncidentRepository {
    /**
     * Incidents of an organization that overlap a range.
     *
     * @param search matched in the title, the monitor, the status page and the error; empty for all
     * @param from   null for no lower bound
     * @param to     null for no upper bound
     */
    public record Filter(int organizationId, String search, Instant from, Instant to) {}

    private static final String COLUMNS =
            "i.id, i.check_id, i.project_id, i.status_page_id, i.title, i.started_at, i.resolved_at, i.error_message";
    private static final String JOINS = " FROM check_incidents i LEFT JOIN synthetic_checks c ON c.id = i.check_id "
            + "LEFT JOIN projects p ON p.id = c.project_id LEFT JOIN status_pages sp ON sp.id = i.status_page_id WHERE ";
    private static final String SELECT = "SELECT " + COLUMNS + " FROM check_incidents i WHERE ";
    private static final String SELECT_NAMED =
            "SELECT " + COLUMNS + ", c.name AS check_name, sp.name AS status_page_name" + JOINS;
    private static final String NEWEST_FIRST = " ORDER BY i.started_at DESC, i.id DESC";
    private static final String IN_ORGANIZATION =
            "(p.organization_id = :organization_id OR sp.organization_id = :organization_id)";
    private static final String ONGOING_SINCE = " AND (i.resolved_at IS NULL OR i.resolved_at >= :since)";

    private final JdbcClient jdbc;

    CheckIncidentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public int open(CheckIncident incident) {
        return Rows.insert(jdbc, "check_incidents", incident);
    }

    public Optional<CheckIncident> findOpenByCheck(int checkId) {
        return jdbc.sql(SELECT + "i.check_id = :check_id AND i.resolved_at IS NULL" + NEWEST_FIRST + " LIMIT 1")
                .param("check_id", checkId).query(CheckIncident.class).optional();
    }

    public void resolve(int id, Instant resolvedAt) {
        jdbc.sql("UPDATE check_incidents SET resolved_at = :resolved_at WHERE id = :id AND resolved_at IS NULL")
                .param("resolved_at", resolvedAt).param("id", id).update();
    }

    public List<CheckIncident> findRecentByCheck(int checkId, int limit) {
        return jdbc.sql(SELECT + "i.check_id = :check_id" + NEWEST_FIRST + " LIMIT :limit")
                .param("check_id", checkId).param("limit", limit).query(CheckIncident.class).list();
    }

    /** Incidents still open or resolved after {@code since}. */
    public List<CheckIncident> findByCheckSince(int checkId, Instant since) {
        return jdbc.sql(SELECT + "i.check_id = :check_id" + ONGOING_SINCE + NEWEST_FIRST)
                .param("check_id", checkId).param("since", since).query(CheckIncident.class).list();
    }

    public List<CheckIncident> findByStatusPageSince(int statusPageId, Instant since) {
        return jdbc.sql(SELECT + "i.status_page_id = :status_page_id" + ONGOING_SINCE + NEWEST_FIRST)
                .param("status_page_id", statusPageId).param("since", since).query(CheckIncident.class).list();
    }

    public Optional<CheckIncident> findByIdInOrganization(int id, int organizationId) {
        return jdbc.sql("SELECT " + COLUMNS + JOINS + "i.id = :id AND " + IN_ORGANIZATION)
                .param("id", id).param("organization_id", organizationId).query(CheckIncident.class).optional();
    }

    public List<OrgIncident> findRecentByOrganization(int organizationId, Instant since, int limit) {
        return jdbc.sql(SELECT_NAMED + IN_ORGANIZATION + ONGOING_SINCE + NEWEST_FIRST + " LIMIT :limit")
                .param("organization_id", organizationId).param("since", since).param("limit", limit)
                .query(OrgIncident.class).list();
    }

    private static String onStatusPage(List<Integer> checkIds) {
        return checkIds.isEmpty() ? "i.status_page_id = :status_page_id"
                : "(i.status_page_id = :status_page_id OR i.check_id IN (:check_ids))";
    }

    private static StatementSpec bindStatusPage(StatementSpec statement, int statusPageId, List<Integer> checkIds) {
        statement.param("status_page_id", statusPageId);
        return checkIds.isEmpty() ? statement : statement.param("check_ids", checkIds);
    }

    /** The page's own incidents and those of its checks, newest first. */
    public List<OrgIncident> findByStatusPage(int statusPageId, List<Integer> checkIds, int limit, long offset) {
        return bindStatusPage(jdbc.sql(SELECT_NAMED + onStatusPage(checkIds) + NEWEST_FIRST + " LIMIT :limit OFFSET :offset"),
                statusPageId, checkIds).param("limit", limit).param("offset", offset).query(OrgIncident.class).list();
    }

    public int countByStatusPage(int statusPageId, List<Integer> checkIds) {
        return bindStatusPage(jdbc.sql("SELECT COUNT(*) FROM check_incidents i WHERE " + onStatusPage(checkIds)),
                statusPageId, checkIds).query(Integer.class).single();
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

    private static StatementSpec bindFilter(StatementSpec statement, Filter filter) {
        statement.param("organization_id", filter.organizationId());
        if (filter.from() != null) {
            statement.param("from", filter.from());
        }
        if (filter.to() != null) {
            statement.param("to", filter.to());
        }
        if (!filter.search().isEmpty()) {
            statement.param("search", Like.contains(filter.search()));
        }
        return statement;
    }

    public List<OrgIncident> findByOrganization(Filter filter, int limit, long offset) {
        return bindFilter(jdbc.sql(SELECT_NAMED + matching(filter) + NEWEST_FIRST + " LIMIT :limit OFFSET :offset"), filter)
                .param("limit", limit).param("offset", offset).query(OrgIncident.class).list();
    }

    public int countByOrganization(Filter filter) {
        return bindFilter(jdbc.sql("SELECT COUNT(*)" + JOINS + matching(filter)), filter).query(Integer.class).single();
    }

    public void updateTitle(int id, String title) {
        jdbc.sql("UPDATE check_incidents SET title = :title WHERE id = :id").param("title", title).param("id", id).update();
    }

    /** Only for incidents recorded by hand; a null {@code resolvedAt} reopens. */
    public void updateManualTimes(int id, Instant startedAt, Instant resolvedAt) {
        jdbc.sql("UPDATE check_incidents SET started_at = :started_at, resolved_at = :resolved_at "
                        + "WHERE id = :id AND status_page_id IS NOT NULL")
                .param("started_at", startedAt).param("resolved_at", resolvedAt).param("id", id).update();
    }

    public void resolveManual(int id, Instant resolvedAt) {
        jdbc.sql("UPDATE check_incidents SET resolved_at = :resolved_at "
                        + "WHERE id = :id AND status_page_id IS NOT NULL AND resolved_at IS NULL")
                .param("resolved_at", resolvedAt).param("id", id).update();
    }

    public void deleteManual(int id) {
        jdbc.sql("DELETE FROM check_incidents WHERE id = :id AND status_page_id IS NOT NULL").param("id", id).update();
    }
}
