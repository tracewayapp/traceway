package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.telemetry.model.AiTrace;
import com.tracewayapp.traceway.telemetry.model.Endpoint;
import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;
import com.tracewayapp.traceway.telemetry.model.Task;
import com.tracewayapp.traceway.telemetry.read.AiReads;
import com.tracewayapp.traceway.telemetry.read.EndpointReads;
import com.tracewayapp.traceway.telemetry.read.ExceptionReads;
import com.tracewayapp.traceway.telemetry.read.GraphStatus;
import com.tracewayapp.traceway.telemetry.read.Span;
import com.tracewayapp.traceway.telemetry.read.SpanGraph;
import com.tracewayapp.traceway.telemetry.read.SpanGraphs;
import com.tracewayapp.traceway.telemetry.read.SpanLookup;
import com.tracewayapp.traceway.telemetry.read.TaskReads;
import com.tracewayapp.traceway.telemetry.read.TelemetryReadException;
import com.tracewayapp.traceway.telemetry.store.SpanOwner;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Everything one trace did across projects: its requests, task runs and LLM calls, nested the way they called each other. */
@Singleton
final class DistributedTrace {
    private final EndpointReads endpointReads;
    private final TaskReads taskReads;
    private final AiReads aiReads;
    private final ExceptionReads exceptionReads;
    private final SpanGraphs spanGraphs;

    @Inject
    DistributedTrace(EndpointReads endpointReads, TaskReads taskReads, AiReads aiReads, ExceptionReads exceptionReads,
            SpanGraphs spanGraphs) {
        this.endpointReads = endpointReads;
        this.taskReads = taskReads;
        this.aiReads = aiReads;
        this.exceptionReads = exceptionReads;
        this.spanGraphs = spanGraphs;
    }

    /** @param parentEntitySpanId the span of the nearest endpoint, task or AI trace above, which spans of no entity may separate */
    record Node(UUID projectId, String projectName, String traceType, String traceId, String spanId, @OmitEmpty Endpoint endpoint,
                @OmitEmpty Task task, @OmitEmpty AiTrace aiTrace, @OmitEmpty GraphStatus spanGraphStatus, List<Span> spans,
                @OmitEmpty OccurrenceErrors.ThrownException exception, @OmitEmpty String parentEntitySpanId) {}

    /** What a node shows: an {@link Endpoint}, {@link Task}, {@link AiTrace}, or null for an exception of its own. */
    private record Entity(UUID projectId, UUID id, String type, String traceId, String spanId, Instant recordedAt, Object row) {
        static Entity of(Endpoint row) {
            return new Entity(row.projectId(), row.id(), "endpoint", row.traceId(), row.spanId(), row.recordedAt(), row);
        }

        static Entity of(Task row) {
            return new Entity(row.projectId(), row.id(), "task", row.traceId(), row.spanId(), row.recordedAt(), row);
        }

        static Entity of(AiTrace row) {
            return new Entity(row.projectId(), row.id(), "ai_trace", row.traceId(), row.spanId(), row.recordedAt(), row);
        }

        static Entity of(ExceptionStackTrace row) {
            return new Entity(row.projectId(), row.id(), "exception", row.traceId(), row.spanId(), row.recordedAt(), null);
        }

        /** Rows of one key are retried deliveries. */
        List<Object> key() {
            return List.of(type, projectId, id, traceId, spanId);
        }

        Optional<SpanLookup> lookup() {
            return traceId.isEmpty() || spanId.isEmpty() ? Optional.empty()
                    : Optional.of(SpanLookup.under(projectId, traceId, spanId, recordedAt));
        }

        <T> T rowAs(Class<T> type) {
            return type.isInstance(row) ? type.cast(row) : null;
        }
    }

    /** @param projects the names of the projects the caller may read, by id */
    List<Node> read(String traceId, Map<UUID, String> projects, Instant at) {
        List<UUID> ids = List.copyOf(projects.keySet());
        Set<List<Object>> seen = new HashSet<>();
        List<Entity> entities = Stream.of(endpointReads.ofTrace(traceId, ids, at).stream().map(Entity::of),
                taskReads.ofTrace(traceId, ids, at).stream().map(Entity::of),
                aiReads.ofTrace(traceId, ids, at).stream().map(Entity::of)).flatMap(rows -> rows)
                .filter(entity -> seen.add(entity.key())).toList();
        List<ExceptionStackTrace> exceptions = exceptionReads.errorsOfTrace(traceId, ids, at).stream()
                .filter(exception -> seen.add(Entity.of(exception).key())).toList();
        Stream<Instant> times = Stream.concat(entities.stream().map(Entity::recordedAt),
                exceptions.stream().map(ExceptionStackTrace::recordedAt));
        SpanParents parents = times.min(Instant::compareTo).map(earliest -> parents(traceId, ids, earliest))
                .orElse(new SpanParents(Map.of()));
        return new Tree(entities, parents).nodes(exceptions, projects);
    }

    /** Without them the nodes still show, side by side. */
    private SpanParents parents(String traceId, List<UUID> projects, Instant at) {
        try {
            return new SpanParents(spanGraphs.parents(
                    projects.stream().map(project -> SpanLookup.trace(project, traceId, at)).toList()));
        } catch (TelemetryReadException e) {
            Log.error("failed to read the span parents of trace " + traceId, e);
            return new SpanParents(Map.of());
        }
    }

    /** The entities of one trace and what lies above their spans. */
    private final class Tree {
        private final List<Entity> entities;
        private final Map<String, List<Entity>> bySpan;
        private final SpanParents parents;

        Tree(List<Entity> entities, SpanParents parents) {
            this.entities = entities;
            this.parents = parents;
            this.bySpan = entities.stream().filter(entity -> !entity.spanId.isEmpty())
                    .collect(Collectors.groupingBy(Entity::spanId));
        }

        /**
         * The first entity on the given spans. Of several on one span it takes the one of the project, because a payload exported
         * to two projects promotes the same span twice.
         */
        private Entity nearest(Stream<String> spans, UUID projectId) {
            List<Entity> candidates = spans.map(bySpan::get).filter(Objects::nonNull).findFirst().orElse(List.of());
            return candidates.stream().filter(entity -> entity.projectId.equals(projectId)).findFirst()
                    .orElseGet(() -> candidates.isEmpty() ? null : candidates.getFirst());
        }

        private Entity owner(ExceptionStackTrace exception) {
            String spanId = exception.spanId();
            return spanId.isEmpty() ? null
                    : nearest(Stream.concat(Stream.of(spanId), parents.above(spanId)), exception.projectId());
        }

        private String parentSpan(Entity entity) {
            Entity parent = entity.spanId.isEmpty() ? null : nearest(parents.above(entity.spanId), entity.projectId);
            return parent == null ? "" : parent.spanId;
        }

        /** An exception shows on the node it happened in, the first one of each; one without an owner is a node of its own. */
        private List<Node> nodes(List<ExceptionStackTrace> exceptions, Map<UUID, String> projects) {
            Map<List<Object>, OccurrenceErrors.ThrownException> thrown = new HashMap<>();
            List<Entity> all = new ArrayList<>(entities);
            for (ExceptionStackTrace exception : exceptions) {
                Entity owner = owner(exception);
                if (owner == null) {
                    owner = Entity.of(exception);
                    all.add(owner);
                }
                thrown.putIfAbsent(owner.key(), OccurrenceErrors.ThrownException.of(exception));
            }
            Map<SpanOwner, SpanGraph> graphs =
                    spanGraphs.under(all.stream().map(Entity::lookup).flatMap(Optional::stream).toList());
            return all.stream().map(entity -> {
                SpanGraph graph = graphs.getOrDefault(new SpanOwner(entity.projectId, entity.traceId, entity.spanId),
                        SpanGraph.EMPTY);
                return new Node(entity.projectId, projects.getOrDefault(entity.projectId, ""), entity.type, entity.traceId,
                        entity.spanId, entity.rowAs(Endpoint.class), entity.rowAs(Task.class), entity.rowAs(AiTrace.class),
                        entity.lookup().isPresent() ? graph.status() : null, graph.spans(), thrown.get(entity.key()),
                        entity.row == null ? "" : parentSpan(entity));
            }).toList();
        }
    }
}
