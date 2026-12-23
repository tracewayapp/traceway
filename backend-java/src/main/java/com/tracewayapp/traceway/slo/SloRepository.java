package com.tracewayapp.traceway.slo;

import com.tracewayapp.traceway.db.Repositories;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

interface SloRepository {
    static SloRepository get() {
        return Repositories.get(SloRepository.class);
    }

    int create(Handle tx, Slo slo);

    /** Writes the definition; the snapshot stays. */
    void update(Handle tx, Slo slo);

    /** Forgets the snapshot and what was computed, for a definition that measures something else from now on. */
    void resetHistory(Handle tx, int id, Instant now);

    /** False when the objective was edited or deleted since {@code revision}. */
    boolean updateSnapshot(Handle tx, int id, int revision, Snapshot snapshot);

    void delete(Handle tx, int id, UUID projectId);

    Optional<Slo> findById(Handle tx, int id);

    Optional<Slo> findByIdForProject(Handle tx, int id, UUID projectId);

    /** By name. */
    List<Slo> findByProject(Handle tx, UUID projectId);

    List<Slo> findEnabled(Handle tx);

    int countBreachedByProject(Handle tx, UUID projectId);
}
