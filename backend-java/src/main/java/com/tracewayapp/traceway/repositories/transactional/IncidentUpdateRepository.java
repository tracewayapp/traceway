package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.models.synthetics.IncidentUpdate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Incident updates in SQLite or PostgreSQL. */
@Repository
public class IncidentUpdateRepository {
    private static final String SELECT = "SELECT id, incident_id, status, message, created_by, created_at FROM incident_updates";

    private final JdbcClient jdbc;

    IncidentUpdateRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public int create(IncidentUpdate update) {
        return Rows.insert(jdbc, "incident_updates", update);
    }

    /** Newest first. */
    public List<IncidentUpdate> findByIncident(int incidentId) {
        return jdbc.sql(SELECT + " WHERE incident_id = :incident_id ORDER BY created_at DESC, id DESC")
                .param("incident_id", incidentId).query(IncidentUpdate.class).list();
    }

    public Optional<IncidentUpdate> findById(int id) {
        return jdbc.sql(SELECT + " WHERE id = :id").param("id", id).query(IncidentUpdate.class).optional();
    }

    public void delete(int id) {
        jdbc.sql("DELETE FROM incident_updates WHERE id = :id").param("id", id).update();
    }

    /** Grouped by incident, newest first within one. */
    public List<IncidentUpdate> findByIncidentIds(List<Integer> incidentIds) {
        if (incidentIds.isEmpty()) {
            return List.of();
        }
        return jdbc.sql(SELECT + " WHERE incident_id IN (:ids) ORDER BY incident_id ASC, created_at DESC, id DESC")
                .param("ids", incidentIds).query(IncidentUpdate.class).list();
    }

    public Map<Integer, Integer> countByIncidentIds(List<Integer> incidentIds) {
        Map<Integer, Integer> counts = new HashMap<>();
        if (!incidentIds.isEmpty()) {
            jdbc.sql("SELECT incident_id, COUNT(*) AS count FROM incident_updates WHERE incident_id IN (:ids) "
                            + "GROUP BY incident_id")
                    .param("ids", incidentIds)
                    .query((rs, ctx) -> counts.put(rs.getInt("incident_id"), rs.getInt("count"))).list();
        }
        return counts;
    }
}
