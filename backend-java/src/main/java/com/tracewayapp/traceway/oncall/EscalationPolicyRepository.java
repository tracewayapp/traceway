package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.oncall.OncallModels.EscalationPolicy;
import java.util.List;
import java.util.Optional;
import org.jdbi.v3.core.Handle;

public interface EscalationPolicyRepository {
    static EscalationPolicyRepository get() {
        return Repositories.get(EscalationPolicyRepository.class);
    }

    Optional<EscalationPolicy> findById(Handle tx, int id);

    List<EscalationPolicy> findByOrganization(Handle tx, int organizationId);

    Optional<EscalationPolicy> findByName(Handle tx, int organizationId, String name);

    int create(Handle tx, EscalationPolicy policy);

    void update(Handle tx, EscalationPolicy policy);

    void delete(Handle tx, int id);
}
