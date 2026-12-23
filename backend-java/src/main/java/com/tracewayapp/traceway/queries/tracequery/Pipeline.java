package com.tracewayapp.traceway.queries.tracequery;

import java.util.List;

/** A selection of spans and the stages that act on the spansets it finds. */
record Pipeline(List<Stage> stages) {
    sealed interface Stage {}

    record Selection(SpansetExpr expr) implements Stage {}

    /** Keeps the spansets for which a comparison of aggregates holds. */
    record Having(String operator, FieldExpr left, FieldExpr right) implements Stage {}

    record GroupBy(FieldExpr expr) implements Stage {}

    /** select(), which only concerns how traces are listed. */
    record Listing() implements Stage {}

    record Coalesce() implements Stage {}
}
