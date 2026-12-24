package com.tracewayapp.traceway.monitors.store;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.monitors.model.CheckIncident;
import com.tracewayapp.traceway.monitors.model.OrgIncident;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** {@code check_incidents}: outages opened by monitors, and those recorded by hand on a status page. */
public interface CheckIncidentRepository {
    static CheckIncidentRepository get() {
        return Repositories.get(CheckIncidentRepository.class);
    }

    int open(Handle tx, CheckIncident incident);

    Optional<CheckIncident> findOpenByCheck(Handle tx, int checkId);

    void resolve(Handle tx, int id, Instant resolvedAt);

    List<CheckIncident> findRecentByCheck(Handle tx, int checkId, int limit);

    /** Incidents still open or resolved after {@code since}. */
    List<CheckIncident> findByCheckSince(Handle tx, int checkId, Instant since);

    List<CheckIncident> findByStatusPageSince(Handle tx, int statusPageId, Instant since);

    Optional<CheckIncident> findByIdInOrganization(Handle tx, int id, int organizationId);

    List<OrgIncident> findRecentByOrganization(Handle tx, int organizationId, Instant since, int limit);

    /** The page's own incidents and those of its checks, newest first. */
    List<OrgIncident> findByStatusPage(Handle tx, int statusPageId, List<Integer> checkIds, int limit, long offset);

    int countByStatusPage(Handle tx, int statusPageId, List<Integer> checkIds);

    /**
     * Incidents of an organization that overlap a range.
     *
     * @param search matched in the title, the monitor, the status page and the error; empty for all
     * @param from   null for no lower bound
     * @param to     null for no upper bound
     */
    record Filter(int organizationId, String search, Instant from, Instant to) {}

    List<OrgIncident> findByOrganization(Handle tx, Filter filter, int limit, long offset);

    int countByOrganization(Handle tx, Filter filter);

    void updateTitle(Handle tx, int id, String title);

    /** Only for incidents recorded by hand; a null {@code resolvedAt} reopens. */
    void updateManualTimes(Handle tx, int id, Instant startedAt, Instant resolvedAt);

    void resolveManual(Handle tx, int id, Instant resolvedAt);

    void deleteManual(Handle tx, int id);
}
