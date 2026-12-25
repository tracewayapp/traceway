package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.Endpoint;
import java.util.List;

/** endpoints_v2. */
public interface EndpointRepository {
    void insert(List<Endpoint> endpoints);
}
