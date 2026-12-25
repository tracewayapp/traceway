package com.tracewayapp.traceway.dto.metrics;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.telemetry.DiscoveredMetric;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/** A metric and the projects that sent it. */
public record OrganizationMetric(String name, List<String> tagKeys, @OmitEmpty String metricType, @OmitEmpty String unit,
        List<UUID> projectIds) {

    public static OrganizationMetric of(UUID projectId, DiscoveredMetric found) {
        return new OrganizationMetric(found.name(), found.tagKeys(), found.metricType(), found.unit(), List.of(projectId));
    }

    /** The same metric of one more project, which may know a type or a unit the others do not. */
    public OrganizationMetric with(UUID projectId, DiscoveredMetric found) {
        return new OrganizationMetric(name, tagKeys, metricType.isEmpty() ? found.metricType() : metricType,
                unit.isEmpty() ? found.unit() : unit, Stream.concat(projectIds.stream(), Stream.of(projectId)).toList());
    }
}
