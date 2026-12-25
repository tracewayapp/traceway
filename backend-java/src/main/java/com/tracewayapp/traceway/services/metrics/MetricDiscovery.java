package com.tracewayapp.traceway.services.metrics;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dto.metrics.OrganizationMetric;
import com.tracewayapp.traceway.dto.metrics.OrganizationMetricsResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.metrics.RegisteredMetric;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.telemetry.DiscoveredMetric;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.query.api.ClientWatch;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.repositories.telemetry.HistogramReads;
import com.tracewayapp.traceway.repositories.telemetry.MetricReads;
import com.tracewayapp.traceway.repositories.transactional.MetricRegistryRepository;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** Which metrics, tags and instances a project or an organization has. */
@Service
public class MetricDiscovery {
    private static final int MAX_ORGANIZATION_PROJECTS = 25;
    private static final Duration WEEK = Duration.ofDays(7);

    private final MetricReads metricReads;
    private final HistogramReads histogramReads;
    private final MetricRegistryRepository metricRegistryRepository;
    private final OrganizationRepository organizationRepository;
    private final ProjectRepository projectRepository;

    MetricDiscovery(MetricReads metricReads, HistogramReads histogramReads, MetricRegistryRepository metricRegistryRepository,
            OrganizationRepository organizationRepository, ProjectRepository projectRepository) {
        this.metricReads = metricReads;
        this.histogramReads = histogramReads;
        this.metricRegistryRepository = metricRegistryRepository;
        this.organizationRepository = organizationRepository;
        this.projectRepository = projectRepository;
    }

    /** The metrics of a range, by default of the last week, by name. */
    public List<DiscoveredMetric> metrics(UUID projectId, String from, String to, BooleanSupplier clientGone) {
        Window window = range(projectId, from, to);
        Map<String, RegisteredMetric> registry = registry(projectId);
        return merged(points(window, "discover metrics"), distributions(window, clientGone)).stream()
                .map(metric -> {
                    RegisteredMetric known = registry.get(metric.name());
                    return known == null ? metric
                            : new DiscoveredMetric(metric.name(), metric.tagKeys(), known.metricType(), known.unit());
                }).toList();
    }

    private static Window range(UUID projectId, String from, String to) {
        Window window = RequestedRange.of(projectId, from, to, Instant.now(), WEEK);
        MetricQueryRules.requireRange(window.from(), window.to());
        return window;
    }

    private List<DiscoveredMetric> points(Window window, String span) {
        try (var _ = Monitoring.startSpan(span)) {
            return metricReads.discover(window);
        }
    }

    private List<DiscoveredMetric> distributions(Window window, BooleanSupplier clientGone) {
        return ClientWatch.reads(clientGone, Interruption.untilCanceled(), () -> histogramReads.discover(window));
    }

    /**
     * The point metrics with the distributions added. A name that has both (points of an earlier release) is listed once, as
     * the distribution.
     */
    private static Collection<DiscoveredMetric> merged(List<DiscoveredMetric> points, List<DiscoveredMetric> distributions) {
        TreeMap<String, DiscoveredMetric> byName = new TreeMap<>();
        points.forEach(metric -> byName.put(metric.name(), metric));
        distributions.forEach(metric -> byName.put(metric.name(), metric));
        return byName.values();
    }

    /** Without it the metrics can still be listed, if without units. */
    private Map<String, RegisteredMetric> registry(UUID projectId) {
        try {
            return metricRegistryRepository.findByProject(projectId).stream()
                    .collect(Collectors.toMap(RegisteredMetric::name, Function.identity(), (_, last) -> last));
        } catch (RuntimeException e) {
            Log.error("failed to load metric registry for discover", e);
            return Map.of();
        }
    }

    /** The servers that sent a metric in a range, by default in the last week. */
    public List<String> instances(UUID projectId, String from, String to) {
        Window window = range(projectId, from, to);
        try (var _ = Monitoring.startSpan("discover instances")) {
            return metricReads.servers(window);
        }
    }

    /** The values a tag of a metric had in the last week, sorted. */
    public List<String> tagValues(UUID projectId, String name, String key, BooleanSupplier clientGone) {
        if (name.isEmpty() || key.isEmpty()) {
            throw ApiException.badRequest("name and key query params are required");
        }
        Window window = lastWeek(projectId);
        TreeSet<String> values;
        try (var _ = Monitoring.startSpan("discover tag values: " + name + "." + key)) {
            values = new TreeSet<>(metricReads.tagValues(window, name, key));
        }
        values.addAll(ClientWatch.reads(clientGone, Interruption.untilCanceled(),
                () -> histogramReads.tagValues(window, name, key)));
        return List.copyOf(values);
    }

    private static Window lastWeek(UUID projectId) {
        return RequestedRange.of(projectId, "", "", Instant.now(), WEEK);
    }

    /** The metrics of every project of an organization in the last week. A project that fails to read is left out. */
    public OrganizationMetricsResponse organization(int userId, int organizationId, BooleanSupplier clientGone) {
        if (organizationRepository.getUserRole(organizationId, userId).isEmpty()) {
            throw ApiException.notFound("Organization not found");
        }
        List<Project> projects = projectRepository.findByOrganizationId(organizationId);
        Map<String, OrganizationMetric> metrics = new LinkedHashMap<>();
        for (Project project : projects.subList(0, Math.min(projects.size(), MAX_ORGANIZATION_PROJECTS))) {
            for (DiscoveredMetric found : ofProject(project.id(), clientGone)) {
                metrics.compute(found.name(), (_, known) -> known == null ? OrganizationMetric.of(project.id(), found)
                        : known.with(project.id(), found));
            }
        }
        return new OrganizationMetricsResponse(List.copyOf(metrics.values()), projects.size() > MAX_ORGANIZATION_PROJECTS);
    }

    private Collection<DiscoveredMetric> ofProject(UUID projectId, BooleanSupplier clientGone) {
        Window window = lastWeek(projectId);
        List<DiscoveredMetric> points;
        try {
            points = points(window, "discover metrics: project " + projectId);
        } catch (RuntimeException e) {
            Log.error("failed to discover metrics for project " + projectId, e);
            return List.of();
        }
        try {
            return merged(points, distributions(window, clientGone));
        } catch (RuntimeException e) {
            Log.error("failed to discover distribution metrics for project " + projectId, e);
            return points;
        }
    }
}
