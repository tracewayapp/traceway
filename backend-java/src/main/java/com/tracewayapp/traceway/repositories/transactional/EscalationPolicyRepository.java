package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.models.oncall.EscalationPolicy;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Escalation policies. */
@Repository
public class EscalationPolicyRepository {
    private static final String SELECT = "SELECT id, organization_id, name, definition, created_by, created_at, updated_at"
            + " FROM escalation_policies ";

    private final JdbcClient jdbc;

    EscalationPolicyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<EscalationPolicy> findById(int id) {
        return jdbc.sql(SELECT + "WHERE id = :id").param("id", id).query(EscalationPolicy.class).optional();
    }

    public List<EscalationPolicy> findByOrganization(int organizationId) {
        return jdbc.sql(SELECT + "WHERE organization_id = :org ORDER BY name ASC, id ASC").param("org", organizationId)
                .query(EscalationPolicy.class).list();
    }

    public Optional<EscalationPolicy> findByName(int organizationId, String name) {
        return jdbc.sql(SELECT + "WHERE organization_id = :org AND LOWER(name) = LOWER(:name)")
                .param("org", organizationId).param("name", name).query(EscalationPolicy.class).optional();
    }

    public int create(EscalationPolicy policy) {
        return Rows.insert(jdbc, "escalation_policies", policy);
    }

    public void update(EscalationPolicy policy) {
        Rows.update(jdbc, "escalation_policies", policy);
    }

    public void delete(int id) {
        jdbc.sql("DELETE FROM escalation_policies WHERE id = :id").param("id", id).update();
    }
}
