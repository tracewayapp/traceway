package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.models.telemetry.GraphStatus;
import com.tracewayapp.traceway.models.telemetry.Span;
import com.tracewayapp.traceway.models.telemetry.SpanGraph;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.stereotype.Repository;

/**
 * Reads traces without ever failing on their size: the topology first, the attributes second, both within limits. A graph
 * that runs into one comes back partial or unavailable and says why.
 */
@Repository
public class SpanGraphs {
    public static final int MAX_ROWS = 20_000;
    static final long MAX_BYTES = 32L << 20;
    public static final int MAX_SPAN_BYTES = 256 << 10;

    private static final int LOOKUP_BATCH = 100;
    private static final int MAX_ANCHORED_READS = 8;
    private static final int ATTRIBUTE_CHUNK = 4000;
    private static final Duration TIME_LIMIT = Duration.ofSeconds(10);
    private static final Comparator<Span> BY_START = Comparator.comparing(Span::startTime).thenComparing(Span::spanId);

    private final SpanReads spanReads;

    SpanGraphs(SpanReads spanReads) {
        this.spanReads = spanReads;
    }

    private static SpanOwner key(Span span) {
        return new SpanOwner(span.projectId(), span.traceId(), span.spanId());
    }

    /** The spans of some traces by id and by parent. */
    private static final class Index {
        private final Map<SpanOwner, Span> byId = new HashMap<>();
        private final Map<SpanOwner, List<SpanOwner>> children = new HashMap<>();

        Index(List<Span> topology) {
            topology.stream().limit(MAX_ROWS).forEach(span -> byId.put(key(span), span));
            byId.forEach((key, span) -> {
                if (!span.parentSpanId().isEmpty() && !span.parentSpanId().equals(span.spanId())) {
                    children.computeIfAbsent(new SpanOwner(span.projectId(), span.traceId(), span.parentSpanId()), parent -> new ArrayList<>()).add(key);
                }
            });
        }

        /** The spans under a span, without that span itself. */
        List<Span> under(SpanOwner root) {
            Deque<SpanOwner> pending = new ArrayDeque<>(children.getOrDefault(root, List.of()));
            Span stored = byId.get(root);
            if (stored != null && stored.parentSpanId().isEmpty()) {
                pending.addAll(orphans(root));
            }
            Set<SpanOwner> visited = new HashSet<>(Set.of(root));
            List<Span> spans = new ArrayList<>();
            while (!pending.isEmpty()) {
                SpanOwner key = pending.pop();
                if (visited.add(key)) {
                    spans.add(byId.get(key));
                    children.getOrDefault(key, List.of()).forEach(pending::push);
                }
            }
            spans.sort(BY_START);
            return spans;
        }

        /**
         * The spans whose parent never arrived, because a collector dropped it. The trace's own root takes them, or
         * everything below them would be hidden; any other span could be the wrong owner.
         */
        private List<SpanOwner> orphans(SpanOwner root) {
            return children.entrySet().stream().filter(entry -> !byId.containsKey(entry.getKey()))
                    .filter(entry -> entry.getKey().traceId().equals(root.traceId())
                            && entry.getKey().projectId().equals(root.projectId()))
                    .flatMap(entry -> entry.getValue().stream()).toList();
        }
    }

    /** The outcome of a graph read being put together. */
    private static final class Draft {
        private final List<Span> spans;
        private final Set<String> reasons = new LinkedHashSet<>();
        private int omitted;

        Draft(List<Span> spans) {
            this.spans = spans;
        }

        SpanGraph finish() {
            return new SpanGraph(spans, new GraphStatus(reasons.isEmpty() ? GraphStatus.COMPLETE : GraphStatus.PARTIAL,
                    List.copyOf(reasons), omitted));
        }
    }

    /** Runs a read, answering empty when it ran out of time or into a limit of the store. */
    private static <T> Optional<T> limited(SpanReads reads, Supplier<T> read) {
        try {
            return Optional.of(read.get());
        } catch (DeadlineExceededException e) {
            Log.warn("a span graph read hit a limit: %s", e.getMessage());
            return Optional.empty();
        } catch (TelemetryReadException e) {
            if (!reads.isReadLimit(e)) {
                throw e;
            }
            Log.warn("a span graph read hit a limit: %s", e.getMessage());
            return Optional.empty();
        }
    }

    /** The spans under an endpoint, a task or an AI trace, with their attributes; none when it names no trace or no span. */
    public SpanGraph under(SpanLookup lookup) {
        return under(List.of(lookup)).getOrDefault(lookup.owner(), SpanGraph.EMPTY);
    }

    /** The same for many at once, which share the limits; one that names no trace or no span is missing. */
    public Map<SpanOwner, SpanGraph> under(List<SpanLookup> lookups) {
        List<SpanLookup> wanted = lookups.stream()
                .filter(lookup -> !lookup.traceId().isEmpty() && !lookup.spanId().isEmpty()).toList();
        return ReadDeadline.within(TIME_LIMIT, () -> {
            Reader reader = new Reader(spanReads);
            for (int start = 0; start < wanted.size(); start += LOOKUP_BATCH) {
                reader.read(wanted.subList(start, Math.min(start + LOOKUP_BATCH, wanted.size())));
            }
            return reader.graphs;
        });
    }

    /** Reads batches of graphs against one budget. */
    private static final class Reader {
        private final SpanReads reads;
        private final Map<SpanOwner, SpanGraph> graphs = new HashMap<>();
        private long budget = MAX_BYTES;
        private int anchoredReads;

        Reader(SpanReads reads) {
            this.reads = reads;
        }

        void read(List<SpanLookup> batch) {
            Map<SpanOwner, SpanLookup> traces = new LinkedHashMap<>();
            batch.forEach(lookup -> traces.putIfAbsent(new SpanOwner(lookup.projectId(), lookup.traceId(), ""), lookup));
            Optional<List<Span>> topology = limited(reads, () -> reads.topology(List.copyOf(traces.values()), 0));
            if (topology.isEmpty()) {
                batch.forEach(lookup -> graphs.put(lookup.owner(), SpanGraph.UNAVAILABLE));
                return;
            }
            Index index = new Index(topology.get());
            boolean truncated = topology.get().size() > MAX_ROWS;
            for (SpanLookup lookup : batch) {
                if (!graphs.containsKey(lookup.owner())) {
                    graphs.put(lookup.owner(), graph(lookup, index, truncated));
                }
            }
        }

        private SpanGraph graph(SpanLookup lookup, Index index, boolean truncated) {
            List<Span> spans = index.under(lookup.owner());
            if (truncated && lookup.startNanos() > 0 && anchoredReads < MAX_ANCHORED_READS) {
                // The cap keeps the earliest spans, which can leave out everything under a span that starts late.
                anchoredReads++;
                List<Span> anchored = limited(reads, () -> reads.topology(List.of(lookup), lookup.startNanos()))
                        .map(rows -> new Index(rows).under(lookup.owner())).orElse(List.of());
                spans = anchored.size() > spans.size() ? anchored : spans;
            }
            Draft draft = new Draft(spans);
            if (truncated) {
                draft.reasons.add(GraphStatus.ROW_LIMIT);
            }
            loadAttributes(lookup, draft);
            return draft.finish();
        }

        private void loadAttributes(SpanLookup lookup, Draft draft) {
            for (int start = 0; start < draft.spans.size(); start += ATTRIBUTE_CHUNK) {
                List<Span> chunk = draft.spans.subList(start, Math.min(start + ATTRIBUTE_CHUNK, draft.spans.size()));
                Map<String, SpanAttributes> loaded = Map.of();
                SpanAttributes missing = SpanAttributes.omitted(GraphStatus.ATTRIBUTE_BUDGET);
                if (budget > 0) {
                    List<String> ids = chunk.stream().map(Span::spanId).toList();
                    Optional<Map<String, SpanAttributes>> read = limited(reads, () -> reads.attributes(lookup, ids, budget));
                    loaded = read.orElse(loaded);
                    missing = read.isPresent() ? SpanAttributes.NONE
                            : SpanAttributes.omitted(GraphStatus.ATTRIBUTES_UNAVAILABLE);
                }
                for (int i = 0; i < chunk.size(); i++) {
                    SpanAttributes attributes = loaded.getOrDefault(chunk.get(i).spanId(), missing);
                    if (attributes.omitted() != null) {
                        draft.omitted++;
                        draft.reasons.add(attributes.omitted());
                    } else {
                        budget -= attributes.bytes();
                    }
                    chunk.set(i, chunk.get(i).withAttributes(attributes.values(), attributes.omitted() != null));
                }
            }
        }
    }

    /**
     * A whole trace, one lookup per project the caller may read. The attributes stay behind: the page asks for those of one
     * span when it is opened, so a trace of 20,000 spans is a few megabytes and not the full attribute budget.
     */
    public SpanGraph trace(List<SpanLookup> lookups) {
        SpanReads reads = spanReads;
        return ReadDeadline.within(TIME_LIMIT, () -> limited(reads, () -> reads.outline(lookups)).map(outline -> {
            Draft draft = new Draft(outline.stream().limit(MAX_ROWS).sorted(BY_START).toList());
            if (outline.size() > MAX_ROWS) {
                draft.reasons.add(GraphStatus.ROW_LIMIT);
                draft.reasons.add(GraphStatus.MOST_IMPORTANT);
            }
            return draft.finish();
        }).orElse(SpanGraph.UNAVAILABLE));
    }

    /**
     * The parent of every span of a trace, across projects. The entities of a trace are joined by the spans between them, and
     * those need not belong to any entity: a gRPC hop reporting to its own project is one. A read cut short by a limit
     * answers what was read.
     */
    public Map<String, String> parents(Collection<SpanLookup> lookups) {
        SpanReads reads = spanReads;
        List<Span> topology = ReadDeadline.within(TIME_LIMIT,
                () -> limited(reads, () -> reads.topology(List.copyOf(lookups), 0)).orElse(List.of()));
        Map<String, String> parents = new HashMap<>();
        for (Span span : topology) {
            if (!span.parentSpanId().isEmpty()) {
                parents.put(span.spanId(), span.parentSpanId());
            }
        }
        return parents;
    }

    /** The attributes of one span; empty when it is not stored inside the window. */
    public Optional<SpanAttributes> attributes(SpanLookup lookup) {
        SpanReads reads = spanReads;
        return ReadDeadline.within(TIME_LIMIT,
                () -> limited(reads, () -> Optional.ofNullable(reads.attributes(lookup, List.of(lookup.spanId()), MAX_BYTES)
                        .get(lookup.spanId())))
                        .orElse(Optional.of(SpanAttributes.omitted(GraphStatus.ATTRIBUTES_UNAVAILABLE))));
    }
}
