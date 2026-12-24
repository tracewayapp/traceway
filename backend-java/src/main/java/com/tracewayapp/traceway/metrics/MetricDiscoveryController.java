package com.tracewayapp.traceway.metrics;

import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.ingest.registry.MetricRegistryRepository;
import com.tracewayapp.traceway.ingest.registry.RegisteredMetric;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.queries.api.ClientWatch;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.telemetry.read.DiscoveredMetric;
import com.tracewayapp.traceway.telemetry.read.HistogramReads;
import com.tracewayapp.traceway.telemetry.read.MetricReads;
import com.tracewayapp.traceway.telemetry.read.Window;
import com.tracewayapp.traceway.util.GoFormat;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/** Which metrics, tags and instances a project or an organization has. */
@Singleton
public final class MetricDiscoveryController {
    private static final int MAX_ORGANIZATION_PROJECTS = 25;
    private static final Duration DEFAULT_RANGE = Duration.ofDays(7);

    private final MetricReads metricReads;
    private final HistogramReads histogramReads;
    private final Db db;
    private final MetricRegistryRepository metricRegistryRepository;
    private final OrganizationRepository organizationRepository;
    private final ProjectRepository projectRepository;

    @Inject
    MetricDiscoveryController(MetricReads metricReads, HistogramReads histogramReads, Db db,
            MetricRegistryRepository metricRegistryRepository, OrganizationRepository organizationRepository,
            ProjectRepository projectRepository) {
        this.metricReads = metricReads;
        this.histogramReads = histogramReads;
        this.db = db;
        this.metricRegistryRepository = metricRegistryRepository;
        this.organizationRepository = organizationRepository;
        this.projectRepository = projectRepository;
    }

    record OrganizationMetric(String name, List<String> tagKeys, @OmitEmpty String metricType, @OmitEmpty String unit,
                              List<UUID> projectIds) {
        OrganizationMetric with(UUID projectId, DiscoveredMetric found) {
            List<UUID> projects = new ArrayList<>(projectIds);
            projects.add(projectId);
            return new OrganizationMetric(name, tagKeys, metricType.isEmpty() ? found.metricType() : metricType,
                    unit.isEmpty() ? found.unit() : unit, projects);
        }
    }

    public void metrics(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        Window window = window(c, projectId);
        List<DiscoveredMetric> points = Failed.within("discover metrics", "failed to discover metrics",
                () -> metricReads.discover(window));
        Collection<DiscoveredMetric> found = merged(points,
                Failed.to("discover distribution metrics", () -> distributions(c, window)));
        c.json(200, GoJson.h("metrics", describe(projectId, found)));
    }

    private List<DiscoveredMetric> distributions(Ctx c, Window window) {
        return ClientWatch.reads(c, Interruption.untilCanceled(), () -> histogramReads.discover(window));
    }

    private static Window window(Ctx c, UUID projectId) {
        Instant now = Instant.now();
        Window window = new Window(projectId, time(c.query("from"), now.minus(DEFAULT_RANGE)), time(c.query("to"), now));
        MetricQueryRequest.requireRange(window.from(), window.to());
        return window;
    }

    static Instant time(String s, Instant fallback) {
        try {
            return s.isEmpty() ? fallback : GoJson.parseTime(s).toInstant();
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    /**
     * The point metrics with the distributions added. A name that has both (points of an earlier release) is listed once, as
     * the distribution.
     */
    private static Collection<DiscoveredMetric> merged(List<DiscoveredMetric> points, List<DiscoveredMetric> distributions) {
        TreeMap<String, DiscoveredMetric> byName = new TreeMap<>();
        points.forEach(m -> byName.put(m.name(), m));
        distributions.forEach(m -> byName.put(m.name(), m));
        return byName.values();
    }

    private List<DiscoveredMetric> describe(UUID projectId, Collection<DiscoveredMetric> metrics) {
        Map<String, RegisteredMetric> registry = new HashMap<>();
        try {
            db.transaction(tx -> metricRegistryRepository.findByProject(tx, projectId))
                    .forEach(r -> registry.put(r.name(), r));
        } catch (RuntimeException e) {
            Log.error("failed to load metric registry for discover", e);
        }
        return metrics.stream().map(m -> {
            RegisteredMetric r = registry.get(m.name());
            return r == null ? m : new DiscoveredMetric(m.name(), m.tagKeys(), r.metricType(), r.unit());
        }).toList();
    }

    public void instances(Ctx c) {
        Window window = window(c, AuthContext.projectId(c));
        c.json(200, GoJson.h("instances", Failed.within("discover instances", "failed to discover instances",
                () -> metricReads.servers(window))));
    }

    public void tagValues(Ctx c) {
        String name = c.query("name");
        String key = c.query("key");
        if (name.isEmpty() || key.isEmpty()) {
            throw HttpException.badRequest("name and key query params are required");
        }
        Window window = lastWeek(AuthContext.projectId(c));
        TreeSet<String> values = new TreeSet<>(Failed.within("discover tag values: " + name + "." + key,
                "failed to discover tag values", () -> metricReads.tagValues(window, name, key)));
        values.addAll(Failed.to("discover dimension values", () -> ClientWatch.reads(c,
                Interruption.untilCanceled(), () -> histogramReads.tagValues(window, name, key))));
        c.json(200, GoJson.h("values", List.copyOf(values)));
    }

    private static Window lastWeek(UUID projectId) {
        Instant now = Instant.now();
        return new Window(projectId, now.minus(DEFAULT_RANGE), now);
    }

    /** Across every project of an organization, for the command palette. A project that fails to read is left out. */
    public void organization(Ctx c) {
        Integer organizationId = GoFormat.atoi(c.query("organizationId"));
        if (organizationId == null) {
            throw HttpException.badRequest("organizationId query param is required");
        }
        int userId = AuthContext.userId(c);
        List<Project> projects = Failed.to("list organization projects", () -> db.transaction(tx ->
                organizationRepository.getUserRole(tx, organizationId, userId).isEmpty()
                        ? null : projectRepository.findByOrganizationId(tx, organizationId)));
        if (projects == null) {
            throw HttpException.notFound("Organization not found");
        }
        Map<String, OrganizationMetric> merged = new LinkedHashMap<>();
        for (Project project : projects.subList(0, Math.min(projects.size(), MAX_ORGANIZATION_PROJECTS))) {
            for (DiscoveredMetric m : discover(c, project.id())) {
                OrganizationMetric entry = merged.getOrDefault(m.name(),
                        new OrganizationMetric(m.name(), m.tagKeys(), m.metricType(), m.unit(), List.of()));
                merged.put(m.name(), entry.with(project.id(), m));
            }
        }
        c.json(200, GoJson.h("metrics", List.copyOf(merged.values()), "truncated", projects.size() > MAX_ORGANIZATION_PROJECTS));
    }

    private Collection<DiscoveredMetric> discover(Ctx c, UUID projectId) {
        Window window = lastWeek(projectId);
        List<DiscoveredMetric> points;
        try (TracedSpan _ = Monitoring.startSpan("discover metrics: project " + projectId)) {
            points = metricReads.discover(window);
        } catch (RuntimeException e) {
            Log.error("failed to discover metrics for project " + projectId, e);
            return List.of();
        }
        try {
            return merged(points, distributions(c, window));
        } catch (RuntimeException e) {
            Log.error("failed to discover distribution metrics for project " + projectId, e);
            return points;
        }
    }
}
