package com.tracewayapp.traceway.queries.promql.engine;

import java.util.ArrayList;
import java.util.List;

/** Hands out the samples of an evaluated series one time after the other. */
final class SeriesCursor {
    private final Series series;
    private final FloatPoints floats;
    private final HistogramPoints histograms;
    private int f;
    private int h;

    SeriesCursor(Series series) {
        this.series = series;
        this.floats = series.floats();
        this.histograms = series.histograms();
    }

    static List<SeriesCursor> of(List<Series> matrix) {
        return matrix.stream().map(SeriesCursor::new).toList();
    }

    /** The sample at this time, or null. Times have to come in order. */
    Sample take(long time) {
        if (f < floats.size() && floats.time(f) == time) {
            return new Sample(series.metric(), time, floats.value(f++), null, series.dropName());
        }
        if (h < histograms.size() && histograms.time(h) == time) {
            return new Sample(series.metric(), time, 0, histograms.value(h++), series.dropName());
        }
        return null;
    }

    /** The vector at this time. */
    static List<Sample> gather(List<SeriesCursor> cursors, long time, SampleBudget budget) {
        List<Sample> vector = new ArrayList<>(cursors.size());
        for (SeriesCursor cursor : cursors) {
            Sample sample = cursor.take(time);
            if (sample != null) {
                vector.add(sample);
                budget.add(1);
            }
        }
        return vector;
    }
}
