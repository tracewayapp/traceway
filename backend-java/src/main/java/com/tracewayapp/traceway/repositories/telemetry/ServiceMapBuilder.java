package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.ServiceMap;
import com.tracewayapp.traceway.util.PortableMath;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

/** Puts the counts of a service map together. */
final class ServiceMapBuilder {
    /** The busiest are kept: a service name per instance or a host per customer would fill the map with boxes nobody can read. */
    static final int MAX_NODES = 150;
    /** Durations are counted in buckets of equal ratio, which puts a percentile within 2.2% with one query for every store. */
    static final int BUCKETS_PER_DOUBLING = 16;
    private static final double NANOS_PER_MILLI = 1e6;

    private static final class Node {
        private final String id;
        private final ServiceMap.Kind kind;
        private final UUID projectId;
        private final String name;
        private final String system;
        private final TreeMap<Long, Long> durations = new TreeMap<>();
        private long calls;
        private long errors;
        private long roots;
        /** How often a queue was read from. */
        private long consumed;

        private Node(String id, ServiceMap.Kind kind, UUID projectId, String name, String system) {
            this.id = id;
            this.kind = kind;
            this.projectId = projectId;
            this.name = name;
            this.system = system;
        }

        /** A queue whose producers are not traced is as busy as its consumers. */
        private ServiceMap.Node build() {
            return new ServiceMap.Node(id, kind, projectId, name, system, Math.max(calls, consumed), errors, roots, p95(durations));
        }
    }

    private record Ends(String from, String to) {}

    private static final class Edge {
        private long calls;
        private long errors;
        private double nanos;
        private String spanId = "";
    }

    private final Map<String, Node> nodes = new HashMap<>();
    private final Map<Ends, Edge> edges = new HashMap<>();
    private final double share;
    private final double scale;
    private final boolean withSpans;

    /** @param share the share of the traces the counts are of */
    ServiceMapBuilder(double share, boolean withSpans) {
        this.share = share;
        this.scale = 1 / share;
        this.withSpans = withSpans;
    }

    void add(ServiceMaps.Entries entries) {
        Node node = service(entries.projectId(), entries.service());
        node.calls += scaled(entries.calls());
        node.errors += scaled(entries.errors());
        node.roots += scaled(entries.roots());
        node.durations.merge(entries.durationBucket(), entries.calls(), Long::sum);
    }

    void add(ServiceMaps.Connection connection) {
        connect(service(connection.fromProject(), connection.fromService()),
                service(connection.toProject(), connection.toService()), connection.calls());
    }

    void add(ServiceMaps.Outgoing outgoing) {
        outgoing.target().dependency().ifPresent(target -> {
            Node service = service(outgoing.projectId(), outgoing.service());
            Node dependency = nodes.computeIfAbsent(target.id(),
                    id -> new Node(id, target.kind(), null, target.name(), target.system()));
            if (outgoing.isConsumer()) {
                dependency.consumed += scaled(outgoing.calls().count());
                connect(dependency, service, outgoing.calls());
            } else {
                dependency.calls += scaled(outgoing.calls().count());
                dependency.errors += scaled(outgoing.calls().errors());
                connect(service, dependency, outgoing.calls());
            }
        });
    }

    /** Two projects may use one name for different services. */
    private Node service(UUID projectId, String name) {
        return nodes.computeIfAbsent(projectId + "|" + name, id -> new Node(id, ServiceMap.Kind.SERVICE, projectId, name, ""));
    }

    private void connect(Node from, Node to, ServiceMaps.Calls calls) {
        Edge edge = edges.computeIfAbsent(new Ends(from.id, to.id), _ -> new Edge());
        edge.calls += scaled(calls.count());
        edge.errors += scaled(calls.errors());
        edge.nanos += calls.nanos() * scale;
        if (withSpans && (edge.spanId.isEmpty() || calls.spanId().compareTo(edge.spanId) < 0)) {
            edge.spanId = calls.spanId();
        }
    }

    private long scaled(long count) {
        return Math.round(count * scale);
    }

    ServiceMap build(boolean isTruncated) {
        List<ServiceMap.Node> busiest = nodes.values().stream().map(Node::build)
                .sorted(Comparator.comparingLong(ServiceMap.Node::calls).reversed().thenComparing(ServiceMap.Node::id))
                .limit(MAX_NODES).toList();
        Set<String> kept = busiest.stream().map(ServiceMap.Node::id).collect(Collectors.toSet());
        List<ServiceMap.Edge> connections = edges.entrySet().stream()
                .filter(entry -> kept.contains(entry.getKey().from()) && kept.contains(entry.getKey().to()))
                .map(entry -> built(entry.getKey(), entry.getValue()))
                .sorted(Comparator.comparingLong(ServiceMap.Edge::calls).reversed().thenComparing(ServiceMap.Edge::from)
                        .thenComparing(ServiceMap.Edge::to)).toList();
        return new ServiceMap(busiest, connections, share, isTruncated || nodes.size() > MAX_NODES);
    }

    private static ServiceMap.Edge built(Ends ends, Edge edge) {
        return new ServiceMap.Edge(ends.from(), ends.to(), edge.calls, edge.errors,
                edge.calls > 0 ? edge.nanos / edge.calls / NANOS_PER_MILLI : 0, edge.spanId);
    }

    /** In milliseconds; 0 without durations. */
    static double p95(TreeMap<Long, Long> durations) {
        long rank = (long) Math.ceil(0.95 * durations.values().stream().mapToLong(Long::longValue).sum());
        long seen = 0;
        for (Map.Entry<Long, Long> bucket : durations.entrySet()) {
            seen += bucket.getValue();
            if (seen >= rank) {
                return PortableMath.exp2((bucket.getKey() + 0.5) / BUCKETS_PER_DOUBLING) / NANOS_PER_MILLI;
            }
        }
        return 0;
    }
}
