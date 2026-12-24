package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.oncall.OncallModels.EscalationPolicy;
import java.util.List;
import java.util.Optional;
import org.jdbi.v3.core.Handle;

public interface EscalationPolicyRepository {
    Optional<EscalationPolicy> findById(Handle tx, int id);

    List<EscalationPolicy> findByOrganization(Handle tx, int organizationId);

    Optional<EscalationPolicy> findByName(Handle tx, int organizationId, String name);

    int create(Handle tx, EscalationPolicy policy);

    void update(Handle tx, EscalationPolicy policy);

    void delete(Handle tx, int id);
}
