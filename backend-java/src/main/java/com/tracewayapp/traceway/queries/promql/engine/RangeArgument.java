package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.parser.Expr;
import java.util.List;

/**
 * The range selector or subquery a function reads.
 *
 * @param range nanoseconds, like the offset
 * @param fixed whether an {@code @} modifier pins it to one time
 */
record RangeArgument(List<SelectedSeries> series, long range, long offset, boolean fixed, boolean anchored, boolean smoothed) {
    static RangeArgument of(Expr.MatrixSelector selector, List<StoredSeries> series) {
        Expr.VectorSelector v = selector.vector();
        List<SelectedSeries> selected = series.stream().map(s -> SelectedSeries.of(s, v.skipHistogramBuckets)).toList();
        return new RangeArgument(selected, selector.range, v.offset, v.timestamp != null, v.anchored, v.smoothed);
    }

    /** {@code start} is the first evaluation time of the function. */
    static RangeArgument of(Expr.Subquery subquery, List<Series> result, long start) {
        boolean fixed = subquery.timestamp != null;
        long offset = fixed ? subquery.originalOffset + (start - subquery.timestamp) * 1_000_000 : subquery.offset;
        return new RangeArgument(result.stream().map(SelectedSeries::of).toList(), subquery.range, offset, fixed, false, false);
    }
}
