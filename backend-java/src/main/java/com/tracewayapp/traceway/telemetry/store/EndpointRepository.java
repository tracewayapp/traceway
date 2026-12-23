package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.telemetry.model.Endpoint;

import java.util.List;

/** endpoints_v2. */
public interface EndpointRepository {
    static EndpointRepository get() {
        return Repositories.get(EndpointRepository.class);
    }

    void insert(List<Endpoint> endpoints);
}
