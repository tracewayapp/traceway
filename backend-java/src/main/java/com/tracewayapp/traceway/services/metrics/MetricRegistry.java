package com.tracewayapp.traceway.services.metrics;

import com.tracewayapp.traceway.dto.metrics.MetricRegistryRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.metrics.RegisteredMetric;
import com.tracewayapp.traceway.repositories.transactional.MetricRegistryRepository;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** What people say about the metrics of a project, whose entries {@link MetricRegistrar} makes when a metric first arrives. */
@Service
public class MetricRegistry {
    private final MetricRegistryRepository metricRegistryRepository;

    MetricRegistry(MetricRegistryRepository metricRegistryRepository) {
        this.metricRegistryRepository = metricRegistryRepository;
    }

    @Transactional
    public RegisteredMetric update(UUID projectId, MetricRegistryRequest request) {
        String type = request.metricType();
        if (!type.isEmpty() && !type.equals(MetricRegistration.GAUGE) && !type.equals(MetricRegistration.COUNTER)) {
            throw ApiException.badRequest("metricType must be 'gauge' or 'counter'");
        }
        RegisteredMetric entry = metricRegistryRepository.findByProjectAndName(projectId, request.name())
                .orElseThrow(() -> ApiException.notFound("metric not found in registry"));
        // A distribution is stored differently from points; its type follows the data.
        boolean retyped = !type.isEmpty() && !entry.metricType().equals(MetricRegistration.HISTOGRAM);
        RegisteredMetric edited = entry.edited(retyped ? type : entry.metricType(),
                request.unit().isEmpty() ? entry.unit() : request.unit(), request.description());
        metricRegistryRepository.update(edited);
        return edited;
    }
}
