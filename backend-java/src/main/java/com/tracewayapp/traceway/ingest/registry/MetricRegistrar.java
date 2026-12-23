package com.tracewayapp.traceway.ingest.registry;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Registers the metrics uploads carry, off the request. Names this process has seen before cost no query. */
public final class MetricRegistrar {
    private record Key(UUID projectId, String name) {}

    private static final Set<Key> KNOWN = ConcurrentHashMap.newKeySet();

    private MetricRegistrar() {}

    /** Registers names whose type and unit the sender did not say. */
    public static void registerNames(UUID projectId, Collection<String> names) {
        register(projectId, names.stream().map(name -> new MetricRegistration(name, "", "")).toList());
    }

    public static void register(UUID projectId, List<MetricRegistration> metrics) {
        List<MetricRegistration> unseen = metrics.stream()
                .filter(metric -> !KNOWN.contains(new Key(projectId, metric.name()))).toList();
        if (unseen.isEmpty()) {
            return;
        }
        Thread.ofVirtual().name("metric-registration").start(() -> {
            try {
                Db.transaction(tx -> {
                    unseen.forEach(metric -> register(tx, projectId, metric));
                    return null;
                });
                unseen.forEach(metric -> KNOWN.add(new Key(projectId, metric.name())));
            } catch (RuntimeException e) {
                Log.error("failed to auto-register metrics", e);
            }
        });
    }

    public static int knownCount() {
        return KNOWN.size();
    }

    private static void register(Handle tx, UUID projectId, MetricRegistration metric) {
        MetricRegistryRepository registry = MetricRegistryRepository.get();
        RegisteredMetric existing = registry.findByProjectAndName(tx, projectId, metric.name());
        if (existing == null) {
            registry.insert(tx, new RegisteredMetric(0, projectId, metric.name(),
                    metric.type().isEmpty() ? defaultType(metric.name()) : metric.type(),
                    metric.unit().isEmpty() ? defaultUnit(metric.name()) : metric.unit(), "", Instant.now()));
        } else if (metric.type().equals(MetricRegistration.HISTOGRAM) && !existing.metricType().equals(MetricRegistration.HISTOGRAM)) {
            // An earlier release stored this distribution point by point and registered it as a gauge.
            registry.update(tx, new RegisteredMetric(existing.id(), projectId, existing.name(), MetricRegistration.HISTOGRAM,
                    metric.unit().isEmpty() ? existing.unit() : metric.unit(), existing.description(), existing.createdAt()));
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
