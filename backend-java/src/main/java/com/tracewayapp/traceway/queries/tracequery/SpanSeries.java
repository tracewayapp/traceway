package com.tracewayapp.traceway.queries.tracequery;

import com.tracewayapp.traceway.queries.promql.engine.FloatPoints;
import com.tracewayapp.traceway.queries.promql.engine.HistogramPoints;
import com.tracewayapp.traceway.queries.promql.engine.QueryValue;
import com.tracewayapp.traceway.queries.promql.engine.Sample;
import com.tracewayapp.traceway.queries.promql.engine.Series;
import java.util.List;

/** One series of a metrics query, with its samples at milliseconds since 1970. */
record SpanSeries(List<SpanLabel> labels, FloatPoints points) {
    /** The series as PromQL would answer them: a vector for an instant query, else a matrix. */
    static QueryValue value(List<SpanSeries> all, boolean isInstant) {
        if (isInstant) {
            return new QueryValue.Vector(all.stream().map(series -> new Sample(SpanLabel.plain(series.labels), series.points.time(0),
                series.points.value(0), null, false)).toList());
        }
        return new QueryValue.Matrix(all.stream()
            .map(series -> new Series(SpanLabel.plain(series.labels), false, series.points, HistogramPoints.NONE)).toList());
    }
}
