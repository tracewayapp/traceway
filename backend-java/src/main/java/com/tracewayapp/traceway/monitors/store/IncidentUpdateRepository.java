package com.tracewayapp.traceway.monitors.store;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.monitors.model.IncidentUpdate;
import org.jdbi.v3.core.Handle;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** {@code incident_updates}, the public timeline of an incident. */
public interface IncidentUpdateRepository {
    static IncidentUpdateRepository get() {
        return Repositories.get(IncidentUpdateRepository.class);
    }

    int create(Handle tx, IncidentUpdate update);

    /** Newest first. */
    List<IncidentUpdate> findByIncident(Handle tx, int incidentId);

    Optional<IncidentUpdate> findById(Handle tx, int id);

    void delete(Handle tx, int id);

    /** Grouped by incident, newest first within one. */
    List<IncidentUpdate> findByIncidentIds(Handle tx, List<Integer> incidentIds);

    Map<Integer, Integer> countByIncidentIds(Handle tx, List<Integer> incidentIds);
}
