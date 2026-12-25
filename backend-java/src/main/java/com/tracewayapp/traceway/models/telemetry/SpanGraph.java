package com.tracewayapp.traceway.models.telemetry;

import java.util.List;

/** The spans of a trace, or under one of its spans, in order of start. */
public record SpanGraph(List<Span> spans, GraphStatus status) {
    public static final SpanGraph EMPTY = new SpanGraph(List.of(), new GraphStatus(GraphStatus.COMPLETE, null, 0));
    public static final SpanGraph UNAVAILABLE =
            new SpanGraph(List.of(), new GraphStatus(GraphStatus.UNAVAILABLE, List.of(GraphStatus.READ_LIMIT), 0));
}
