package com.tracewayapp.traceway.queries.promquery;

import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.queries.QueryError;
import com.tracewayapp.traceway.queries.promql.engine.Engine;
import com.tracewayapp.traceway.queries.promql.engine.EngineOptions;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.promql.engine.QueryException;
import com.tracewayapp.traceway.queries.promql.engine.SeriesSource;
import com.tracewayapp.traceway.queries.promql.parser.Expr;
import com.tracewayapp.traceway.queries.promql.parser.ParseException;
import com.tracewayapp.traceway.queries.promql.parser.PromqlParser;

/** Evaluates a PromQL expression over any source of series, within the limits every query has. */
public final class PromqlRun {
    private static final int MAX_SAMPLES_HELD = 10_000_000;
    private static final Engine ENGINE = new Engine(new EngineOptions(MAX_SAMPLES_HELD, range -> ReadPlan.SUBQUERY_STEP));

    private PromqlRun() {}

    /**
     * Times are in milliseconds, and a step of 0 is an instant query at {@code end}. Throws {@link QueryError} of type
     * bad_data for an expression that cannot run, else what the engine throws.
     */
    public static Engine.Result execute(
        Expr expr, long start, long end, long step, long lookback, SeriesSource source, Interruption interruption
    ) {
        Expr query;
        try {
            // Parsed again so that positions are those of the expression as it is now, as Prometheus reports them.
            query = PromqlParser.parse(expr.toString());
            if (step != 0) {
                Engine.requireRangeable(query);
            }
        } catch (ParseException | QueryException e) {
            throw QueryError.badData(e.getMessage());
        }
        if (Monitoring.enabled()) {
            Monitoring.setAttribute("query", "EVAL " + query);
        }
        return step == 0 ? ENGINE.instant(query, end, lookback, source, interruption)
            : ENGINE.range(query, start, end, step, lookback, source, interruption);
    }
}
