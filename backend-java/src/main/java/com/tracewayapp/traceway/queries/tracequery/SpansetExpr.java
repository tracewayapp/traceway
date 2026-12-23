package com.tracewayapp.traceway.queries.tracequery;

/** Selects spans of a trace. */
sealed interface SpansetExpr {
    /**
     * {@code { condition }}.
     *
     * @param condition null to select every span
     * @param ofEvents whether the condition reads events, so that it is checked against each event of the span
     * @param ofLinks the same for links
     */
    record Filter(FieldExpr condition, boolean ofEvents, boolean ofLinks) implements SpansetExpr {
        static Filter of(FieldExpr condition) {
            boolean[] reads = new boolean[2];
            FieldExpr.forEachAttribute(condition, attribute -> {
                reads[0] |= attribute.isOfEvent();
                reads[1] |= attribute.isOfLink();
            });
            return new Filter(condition, reads[0], reads[1]);
        }
    }

    /** Two selections combined, or related through the tree of the trace. */
    record Combined(String operator, SpansetExpr left, SpansetExpr right) implements SpansetExpr {}

    record Nested(Pipeline pipeline) implements SpansetExpr {}
}
