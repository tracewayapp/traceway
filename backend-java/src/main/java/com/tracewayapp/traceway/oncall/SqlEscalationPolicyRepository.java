package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.oncall.OncallModels.EscalationPolicy;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.List;
import java.util.Optional;
import org.jdbi.v3.core.Handle;

/** SQLite and PostgreSQL. */
@Singleton
final class SqlEscalationPolicyRepository implements EscalationPolicyRepository {
    private static final String SELECT = "SELECT id, organization_id, name, definition, created_by, created_at, updated_at"
            + " FROM escalation_policies ";

    @Inject
    SqlEscalationPolicyRepository() {
}

    @Override
    public Optional<EscalationPolicy> findById(Handle tx, int id) {
        return tx.createQuery(SELECT + "WHERE id = :id").bind("id", id).mapTo(EscalationPolicy.class).findFirst();
    }

    @Override
    public List<EscalationPolicy> findByOrganization(Handle tx, int organizationId) {
        return tx.createQuery(SELECT + "WHERE organization_id = :org ORDER BY name ASC, id ASC").bind("org", organizationId)
                .mapTo(EscalationPolicy.class).list();
    }

    @Override
    public Optional<EscalationPolicy> findByName(Handle tx, int organizationId, String name) {
        return tx.createQuery(SELECT + "WHERE organization_id = :org AND LOWER(name) = LOWER(:name)")
                .bind("org", organizationId).bind("name", name).mapTo(EscalationPolicy.class).findFirst();
    }

    @Override
    public int create(Handle tx, EscalationPolicy policy) {
        return Rows.insert(tx, "escalation_policies", policy);
    }

    @Override
    public void update(Handle tx, EscalationPolicy policy) {
        Rows.update(tx, "escalation_policies", policy);
    }

    @Override
    public void delete(Handle tx, int id) {
        tx.createUpdate("DELETE FROM escalation_policies WHERE id = :id").bind("id", id).execute();
    }
}
