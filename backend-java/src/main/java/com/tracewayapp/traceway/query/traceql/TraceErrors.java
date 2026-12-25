package com.tracewayapp.traceway.query.traceql;

import com.tracewayapp.traceway.query.QueryError;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.query.promql.engine.QueryException;
import java.util.function.Supplier;

/** Turns what ends an evaluation into the error the APIs report. */
final class TraceErrors {
    private TraceErrors() {}

    static <T> T reporting(Interruption interruption, Supplier<T> work) {
        try {
            return work.get();
        } catch (QueryError e) {
            throw e;
        } catch (RuntimeException e) {
            QueryException.Kind kind = e instanceof QueryException q ? q.kind() : null;
            if (kind == QueryException.Kind.TIMEOUT || interruption.isExpired()) {
                throw new QueryError(QueryError.Type.TIMEOUT, "the query timed out after " + TraceQuery.TIMEOUT.toSeconds()
                    + "s; shorten the range or add conditions", e);
            }
            if (kind == QueryException.Kind.CANCELED || interruption.isCanceled()) {
                throw new QueryError(QueryError.Type.CANCELED, "the request was canceled", e);
            }
            throw new QueryError(QueryError.Type.INTERNAL, String.valueOf(e.getMessage()), e);
        }
    }
}
