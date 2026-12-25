package com.tracewayapp.traceway.services.metrics;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.models.metrics.RegisteredMetric;
import com.tracewayapp.traceway.repositories.transactional.MetricRegistryRepository;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;

/** Registers the metrics uploads carry. Names this process has seen before cost no query. */
@Service
public class MetricRegistrar {
    /** A name known as a gauge is looked at again when it arrives as a distribution, which changes its row. */
    private record Key(UUID projectId, String name, boolean histogram) {
        static Key of(UUID projectId, MetricRegistration metric) {
            return new Key(projectId, metric.name(), metric.type().equals(MetricRegistration.HISTOGRAM));
        }
    }

    private final Db db;
    private final MetricRegistryRepository metricRegistryRepository;
    private final Set<Key> known = ConcurrentHashMap.newKeySet();

    MetricRegistrar(Db db, MetricRegistryRepository metricRegistryRepository) {
        this.db = db;
        this.metricRegistryRepository = metricRegistryRepository;
    }

    /** Registers in the background names whose type and unit the sender did not say. */
    public void registerNames(UUID projectId, Collection<String> names) {
        register(projectId, names.stream().map(name -> new MetricRegistration(name, "", "")).toList());
    }

    public void register(UUID projectId, List<MetricRegistration> metrics) {
        List<MetricRegistration> unseen = unseen(projectId, metrics);
        if (!unseen.isEmpty()) {
            Thread.ofVirtual().name("metric-registration").start(() -> store(projectId, unseen));
        }
    }

    /** For a caller that is off the request already, such as the last flush before the process ends. */
    public void registerNow(UUID projectId, List<MetricRegistration> metrics) {
        List<MetricRegistration> unseen = unseen(projectId, metrics);
        if (!unseen.isEmpty()) {
            store(projectId, unseen);
        }
    }

    private List<MetricRegistration> unseen(UUID projectId, List<MetricRegistration> metrics) {
        return metrics.stream().filter(metric -> !known.contains(Key.of(projectId, metric))).toList();
    }

    private void store(UUID projectId, List<MetricRegistration> metrics) {
        try {
            db.transaction(() -> {
                metrics.forEach(metric -> register(projectId, metric));
                return null;
            });
            metrics.forEach(metric -> known.add(Key.of(projectId, metric)));
        } catch (RuntimeException e) {
            Log.error("failed to auto-register metrics", e);
        }
    }

    public int knownCount() {
        return known.size();
    }

    private void register(UUID projectId, MetricRegistration metric) {
        RegisteredMetric existing = metricRegistryRepository.findByProjectAndName(projectId, metric.name()).orElse(null);
        if (existing == null) {
            metricRegistryRepository.insert(new RegisteredMetric(0, projectId, metric.name(),
                    metric.type().isEmpty() ? defaultType(metric.name()) : metric.type(),
                    metric.unit().isEmpty() ? defaultUnit(metric.name()) : metric.unit(), "", Instant.now()));
        } else if (metric.type().equals(MetricRegistration.HISTOGRAM)
                && !existing.metricType().equals(MetricRegistration.HISTOGRAM)) {
            // An earlier release stored this distribution point by point and registered it as a gauge.
            metricRegistryRepository.update(existing.edited(MetricRegistration.HISTOGRAM,
                    metric.unit().isEmpty() ? existing.unit() : metric.unit(), existing.description()));
        }
    }

    private static String defaultType(String name) {
        return switch (name) {
            case "go.num_gc", "go.gc_pause" -> MetricRegistration.COUNTER;
            default -> MetricRegistration.GAUGE;
        };
    }

    private static String defaultUnit(String name) {
        return switch (name) {
            case "cpu.used_pcnt" -> "%";
            case "mem.used", "mem.total" -> "MB";
            case "go.go_routines", "go.heap_objects", "go.num_gc" -> "count";
            case "go.gc_pause" -> "ns";
            default -> "";
        };
    }
}
