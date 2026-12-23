package com.tracewayapp.traceway.queries.tracequery;

import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.telemetry.store.SpanTimes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/** The spans of one trace in the order they start, related by the tree of their parents. */
final class Trace {
    private final List<TraceSpan> spans;
    private final TraceSpan root;
    private final long duration;

    private Trace(List<TraceSpan> spans) {
        this.spans = spans;
        long start = 0;
        long end = 0;
        TraceSpan first = null;
        for (TraceSpan span : spans) {
            start = span.order == 0 || Long.compareUnsigned(span.start(), start) < 0 ? span.start() : start;
            end = Long.compareUnsigned(span.end(), end) > 0 ? span.end() : end;
            first = first == null && span.parentId().isEmpty() ? span : first;
        }
        this.duration = SpanTimes.duration(start, end);
        this.root = first;
    }

    static Trace of(Collection<StoredSpan> stored, Map<String, String> tags, Interruption interruption) {
        List<TraceSpan> spans = new ArrayList<>(stored.size());
        for (StoredSpan row : stored) {
            interruption.check("trace decoding");
            TraceSpan span = TraceSpan.decode(row);
            if (span.hasTags(tags)) {
                spans.add(span);
            }
        }
        return of(spans);
    }

    static Trace of(List<TraceSpan> spans) {
        List<TraceSpan> ordered = new ArrayList<>(spans);
        ordered.sort(Comparator.comparing(TraceSpan::start, Long::compareUnsigned).thenComparing(TraceSpan::id));
        Map<String, TraceSpan> byId = new HashMap<>();
        for (int i = 0; i < ordered.size(); i++) {
            ordered.get(i).order = i;
            byId.put(ordered.get(i).id(), ordered.get(i));
        }
        Trace trace = new Trace(ordered);
        for (TraceSpan span : ordered) {
            span.trace = trace;
            TraceSpan parent = span.parentId().isEmpty() ? null : byId.get(span.parentId());
            if (parent != span) {
                span.parent = parent;
            }
        }
        cutCycles(ordered);
        for (TraceSpan span : ordered) {
            if (span.parent != null) {
                span.parent.childCount++;
            }
        }
        numberNestedSets(ordered);
        return trace;
    }

    /** Spans can name each other as parents, and a walk up such a cycle would never end. */
    private static void cutCycles(List<TraceSpan> spans) {
        // The walk that came past a span, 0 for none.
        int[] walks = new int[spans.size()];
        for (TraceSpan start : spans) {
            int walk = start.order + 1;
            for (TraceSpan span = start; span != null && walks[span.order] == 0; span = span.parent) {
                walks[span.order] = walk;
                if (span.parent != null && walks[span.parent.order] == walk) {
                    span.parent = null;
                }
            }
        }
    }

    private record Visit(TraceSpan span, Iterator<TraceSpan> children) {}

    /** Walks the tree from its roots, counting from 1, with the children of a span in the order they started. */
    private static void numberNestedSets(List<TraceSpan> spans) {
        List<List<TraceSpan>> children = new ArrayList<>(spans.size());
        spans.forEach(span -> children.add(span.childCount == 0 ? List.of() : new ArrayList<>(span.childCount)));
        for (TraceSpan span : spans) {
            if (span.parent != null) {
                children.get(span.parent.order).add(span);
            }
        }
        int number = 0;
        Deque<Visit> open = new ArrayDeque<>();
        for (TraceSpan root : spans) {
            if (root.parent != null) {
                continue;
            }
            root.left = ++number;
            open.push(new Visit(root, children.get(root.order).iterator()));
            while (!open.isEmpty()) {
                Visit visit = open.peek();
                if (visit.children.hasNext()) {
                    TraceSpan child = visit.children.next();
                    child.left = ++number;
                    open.push(new Visit(child, children.get(child.order).iterator()));
                } else {
                    visit.span.right = ++number;
                    open.pop();
                }
            }
        }
    }

    List<TraceSpan> spans() {
        return spans;
    }

    /** The first span without a parent, null when it has not been received. */
    TraceSpan root() {
        return root;
    }

    long duration() {
        return duration;
    }
}
