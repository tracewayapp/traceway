package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.Endpoint;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** endpoints_v2. */
public interface EndpointRepository {
    void insert(List<Endpoint> endpoints);

    /** Rows to fill for the project; null when the store takes them only as {@link Endpoint}s. */
    default @Nullable EndpointRows newRows(UUID projectId) {
        return null;
    }
}
