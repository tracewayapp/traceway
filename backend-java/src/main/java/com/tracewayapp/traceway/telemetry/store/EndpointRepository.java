package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.telemetry.model.Endpoint;

import java.util.List;

/** endpoints_v2. */
public interface EndpointRepository {
    void insert(List<Endpoint> endpoints);
}
