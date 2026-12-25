package com.tracewayapp.traceway.query.traceql;

import com.tracewayapp.traceway.query.DeepStack;
import com.tracewayapp.traceway.query.QueryError;
import com.tracewayapp.traceway.query.promql.engine.QueryValue;
import com.tracewayapp.traceway.query.text.ByteText;
import com.tracewayapp.traceway.repositories.telemetry.SpanStore;
import java.time.Duration;
import org.springframework.stereotype.Component;

/**
 * Evaluates TraceQL over Traceway's spans. Tempo is licensed under the AGPL, so the parser and the evaluator are Traceway's
 * own.
 */
@Component
public class TraceQuery {
    public static final Duration TIMEOUT = Duration.ofSeconds(30);
    public static final Duration MAX_RANGE = Duration.ofHours(721);
    /** In bytes of UTF-8. */
    public static final int MAX_QUERY_LENGTH = 16 << 10;

    private final SpanStore spanStore;

    TraceQuery(SpanStore spanStore) {
        this.spanStore = spanStore;
    }

    /** Throws {@link QueryError} of type bad_data. */
    public static TraceqlQuery parse(String query) {
        int length = ByteText.utf8Length(query);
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
