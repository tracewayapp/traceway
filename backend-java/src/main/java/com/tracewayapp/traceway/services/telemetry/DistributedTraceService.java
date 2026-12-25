package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dto.telemetry.AiTraceResponse;
import com.tracewayapp.traceway.dto.telemetry.DistributedTraceResponse;
import com.tracewayapp.traceway.dto.telemetry.DistributedTraceResponse.Node;
import com.tracewayapp.traceway.dto.telemetry.EndpointResponse;
import com.tracewayapp.traceway.dto.telemetry.Period;
import com.tracewayapp.traceway.dto.telemetry.TaskResponse;
import com.tracewayapp.traceway.dto.telemetry.ThrownExceptionResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.telemetry.AiTrace;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.models.telemetry.SpanGraph;
import com.tracewayapp.traceway.models.telemetry.Task;
import com.tracewayapp.traceway.repositories.telemetry.AiReads;
import com.tracewayapp.traceway.repositories.telemetry.EndpointReads;
import com.tracewayapp.traceway.repositories.telemetry.ExceptionReads;
import com.tracewayapp.traceway.repositories.telemetry.SpanGraphs;
import com.tracewayapp.traceway.repositories.telemetry.SpanLookup;
import com.tracewayapp.traceway.repositories.telemetry.SpanOwner;
import com.tracewayapp.traceway.repositories.telemetry.TaskReads;
import com.tracewayapp.traceway.repositories.telemetry.TelemetryReadException;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/** Everything one trace did across projects: its requests, task runs and LLM calls, nested the way they called each other. */
@Service
public class DistributedTraceService {
    private final EndpointReads endpointReads;
    private final TaskReads taskReads;
    private final AiReads aiReads;
    private final ExceptionReads exceptionReads;
    private final SpanGraphs spanGraphs;
    private final ProjectRepository projectRepository;

    DistributedTraceService(EndpointReads endpointReads, TaskReads taskReads, AiReads aiReads, ExceptionReads exceptionReads,
            SpanGraphs spanGraphs, ProjectRepository projectRepository) {
        this.endpointReads = endpointReads;
        this.taskReads = taskReads;
        this.aiReads = aiReads;
        this.exceptionReads = exceptionReads;
        this.spanGraphs = spanGraphs;
        this.projectRepository = projectRepository;
    }

    /** What a node shows: an {@link Endpoint}, a {@link Task}, an {@link AiTrace}, or null for an exception of its own. */
    private record Entity(UUID projectId, UUID id, String type, String traceId, String spanId, Instant recordedAt,
            @Nullable Object row) {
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

        /** What the node shows of its row, null when that is of another type. */
        <T, R> @Nullable R show(Class<T> type, Function<T, R> shown) {
            return type.isInstance(row) ? shown.apply(type.cast(row)) : null;
        }
    }

    /** @param recordedAt when about the trace ran, now without it */
    public DistributedTraceResponse get(int userId, String id, @Nullable Instant recordedAt) {
        String traceId = OtelIds.normalize(id);
        if (!OtelIds.isTrace(traceId)) {
            throw ApiException.badRequest("Invalid traceId");
        }
        Map<UUID, String> projects = new LinkedHashMap<>();
        projectRepository.findByUserId(userId).forEach(project -> projects.put(project.id(), project.name()));
        if (projects.isEmpty()) {
            return new DistributedTraceResponse(traceId, List.of());
        }
        boolean timed = recordedAt != null && !recordedAt.equals(Period.UNSET);
        return new DistributedTraceResponse(traceId, nodes(traceId, projects, timed ? recordedAt : Instant.now()));
    }

    /** @param projects the names of the projects the caller may read, by id */
    private List<Node> nodes(String traceId, Map<UUID, String> projects, Instant at) {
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
        private @Nullable Entity nearest(Stream<String> spans, UUID projectId) {
            List<Entity> candidates = spans.map(bySpan::get).filter(Objects::nonNull).findFirst().orElse(List.of());
            return candidates.stream().filter(entity -> entity.projectId.equals(projectId)).findFirst()
                    .orElseGet(() -> candidates.isEmpty() ? null : candidates.getFirst());
        }

        private @Nullable Entity owner(ExceptionStackTrace exception) {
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
            Map<List<Object>, ThrownExceptionResponse> thrown = new HashMap<>();
            List<Entity> all = new ArrayList<>(entities);
            for (ExceptionStackTrace exception : exceptions) {
                Entity owner = owner(exception);
                if (owner == null) {
                    owner = Entity.of(exception);
                    all.add(owner);
                }
                thrown.putIfAbsent(owner.key(), ThrownExceptionResponse.of(exception));
            }
            Map<SpanOwner, SpanGraph> graphs =
                    spanGraphs.under(all.stream().map(Entity::lookup).flatMap(Optional::stream).toList());
            return all.stream().map(entity -> {
                SpanGraph graph = graphs.getOrDefault(new SpanOwner(entity.projectId, entity.traceId, entity.spanId),
                        SpanGraph.EMPTY);
                return new Node(entity.projectId, projects.getOrDefault(entity.projectId, ""), entity.type, entity.traceId,
                        entity.spanId, entity.show(Endpoint.class, EndpointResponse::of),
                        entity.show(Task.class, TaskResponse::of),
                        entity.show(AiTrace.class, AiTraceResponse::of),
                        entity.lookup().isPresent() ? graph.status() : null, graph.spans(), thrown.get(entity.key()),
                        entity.row == null ? "" : parentSpan(entity));
            }).toList();
        }
    }
}
