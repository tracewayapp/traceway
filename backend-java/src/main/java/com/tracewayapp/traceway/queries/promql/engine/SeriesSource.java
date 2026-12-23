package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import java.util.List;

/** Where the engine reads series from. One source serves one query. */
@FunctionalInterface
public interface SeriesSource {
    /** The series that satisfy every matcher, with their samples in at least the hinted time range. */
    List<StoredSeries> select(SelectHints hints, List<Matcher> matchers, Annotations annotations);
}
