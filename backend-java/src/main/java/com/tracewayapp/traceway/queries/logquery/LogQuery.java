package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.promquery.PromResult;
import java.time.Duration;

/** Evaluates LogQL over Traceway's logs. */
public final class LogQuery {
    /** The longest range of a query, 721 hours. */
    public static final Duration MAX_RANGE = Duration.ofHours(721);

    private LogQuery() {}

    /** Parses a metric query of a dashboard; throws {@link com.tracewayapp.traceway.queries.QueryError} of type bad_data. */
    public static MetricQuery parseDashboard(String query, Duration interval, Duration range) {
        throw new UnsupportedOperationException("not ported yet");
    }

    /** Replaces the dashboard variables and leaves any other reference as written. */
    public static String expandVariables(String query, Duration interval, Duration range) {
        throw new UnsupportedOperationException("not ported yet");
    }

    public static PromResult runMetric(MetricRequest request) {
        throw new UnsupportedOperationException("not ported yet");
    }
}
