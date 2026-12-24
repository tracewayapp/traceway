package com.tracewayapp.traceway.monitors.store;

import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.monitors.model.IncidentUpdate;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Incident updates in SQLite or PostgreSQL. */
@Singleton
public final class SqlIncidentUpdateRepository implements IncidentUpdateRepository {
    private static final String SELECT = "SELECT id, incident_id, status, message, created_by, created_at FROM incident_updates";

    @Inject
    SqlIncidentUpdateRepository() {
}

    @Override
    public int create(Handle tx, IncidentUpdate update) {
        return Rows.insert(tx, "incident_updates", update);
    }

    @Override
    public List<IncidentUpdate> findByIncident(Handle tx, int incidentId) {
        return tx.createQuery(SELECT + " WHERE incident_id = :incident_id ORDER BY created_at DESC, id DESC")
                .bind("incident_id", incidentId).mapTo(IncidentUpdate.class).list();
    }

    @Override
    public Optional<IncidentUpdate> findById(Handle tx, int id) {
        return tx.createQuery(SELECT + " WHERE id = :id").bind("id", id).mapTo(IncidentUpdate.class).findFirst();
    }

    @Override
    public void delete(Handle tx, int id) {
        tx.createUpdate("DELETE FROM incident_updates WHERE id = :id").bind("id", id).execute();
    }

    @Override
    public List<IncidentUpdate> findByIncidentIds(Handle tx, List<Integer> incidentIds) {
        if (incidentIds.isEmpty()) {
            return List.of();
        }
        return tx.createQuery(SELECT + " WHERE incident_id IN (<ids>) ORDER BY incident_id ASC, created_at DESC, id DESC")
                .bindList("ids", incidentIds).mapTo(IncidentUpdate.class).list();
    }

    @Override
    public Map<Integer, Integer> countByIncidentIds(Handle tx, List<Integer> incidentIds) {
        Map<Integer, Integer> counts = new HashMap<>();
        if (!incidentIds.isEmpty()) {
            tx.createQuery("SELECT incident_id, COUNT(*) AS count FROM incident_updates WHERE incident_id IN (<ids>) GROUP BY incident_id")
                    .bindList("ids", incidentIds)
                    .map((rs, ctx) -> counts.put(rs.getInt("incident_id"), rs.getInt("count"))).list();
        }
        return counts;
    }
}
