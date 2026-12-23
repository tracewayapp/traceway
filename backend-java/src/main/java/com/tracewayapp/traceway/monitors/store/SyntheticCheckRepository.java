package com.tracewayapp.traceway.monitors.store;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.monitors.model.SyntheticCheck;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** {@code synthetic_checks}. */
public interface SyntheticCheckRepository {
    static SyntheticCheckRepository get() {
        return Repositories.get(SyntheticCheckRepository.class);
    }

    int create(Handle tx, SyntheticCheck check);

    /**
     * Writes only what a user edits. The run state belongs to {@link #applyRunState}: a whole-row write could undo a run
     * finishing at the same time on PostgreSQL.
     */
    void update(Handle tx, SyntheticCheck check);

    void delete(Handle tx, int id, UUID projectId);

    Optional<SyntheticCheck> findById(Handle tx, int id);

    /**
     * Locks the row on PostgreSQL until the transaction ends, so two results of one check cannot both decide a
     * transition from the same state. Runs and incidents that reference the check can still be inserted meanwhile.
     */
    Optional<SyntheticCheck> findByIdForUpdate(Handle tx, int id);

    Optional<SyntheticCheck> findByIdForProject(Handle tx, int id, UUID projectId);

    Optional<SyntheticCheck> findByIdInOrganization(Handle tx, int id, int organizationId);

    List<SyntheticCheck> findByProject(Handle tx, UUID projectId);

    List<SyntheticCheck> findByOrganization(Handle tx, int organizationId);

    /** Enabled checks whose next run is due, longest due first. */
    List<SyntheticCheck> findDueEnabled(Handle tx, Instant now, int limit);

    void setNextRun(Handle tx, int id, Instant nextRunAt);

    /** Stores the outcome of a run; {@code stateChangeAt} is null when the status did not change. */
    void applyRunState(Handle tx, int id, String status, int consecutiveFailures, Instant lastRunAt, Instant stateChangeAt);

    int countDownByProject(Handle tx, UUID projectId);

    int countDownByOrganization(Handle tx, int organizationId);

    int countDownAll(Handle tx);
}
