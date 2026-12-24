package com.tracewayapp.traceway.queries.tracequery;

import com.tracewayapp.traceway.queries.DeepStack;
import com.tracewayapp.traceway.queries.QueryError;
import com.tracewayapp.traceway.queries.promql.engine.QueryValue;
import com.tracewayapp.traceway.queries.text.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;

/**
 * Evaluates TraceQL over Traceway's spans. Tempo is licensed under the AGPL, so the parser and the evaluator are Traceway's
 * own.
 */
@Singleton
public final class TraceQuery {
    public static final Duration TIMEOUT = Duration.ofSeconds(30);
    public static final Duration MAX_RANGE = Duration.ofHours(721);
    /** In bytes of UTF-8. */
    public static final int MAX_QUERY_LENGTH = 16 << 10;

    private final SpanStore spanStore;

    @Inject
    TraceQuery(SpanStore spanStore) {
        this.spanStore = spanStore;
    }

    /** Throws {@link QueryError} of type bad_data. */
    public static TraceqlQuery parse(String query) {
        int length = GoStrings.utf8Length(query);
        if (length > MAX_QUERY_LENGTH) {
            throw QueryError.badData("the query is " + length + " bytes long; a query may be at most " + MAX_QUERY_LENGTH);
        }
        try {
            return DeepStack.call(query.length(), () -> TraceqlParser.parse(query));
        } catch (TraceqlException e) {
            throw QueryError.badData(e.getMessage());
        }
    }

    /** Evaluates a metrics query to a matrix, or a vector for an instant query; throws {@link QueryError}. */
    public QueryValue metrics(TraceMetricsRequest request) {
        boolean isInstant = request.step() == null || request.step().isZero();
        return SpanSeries.value(new TraceEngine(spanStore, TraceLimits.DEFAULT).metrics(request), isInstant);
    }
}
