package com.tracewayapp.traceway.query.logql;

import com.tracewayapp.traceway.query.QueryError;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.query.promql.engine.QueryException;
import com.tracewayapp.traceway.repositories.telemetry.sql.StoreException;
import java.util.function.Supplier;

/** Turns what ends an evaluation into the error the APIs report. */
final class LogErrors {
    private LogErrors() {}

    static <T> T reporting(Interruption interruption, Supplier<T> work) {
        try {
            return work.get();
        } catch (QueryError e) {
            throw e;
        } catch (RuntimeException e) {
            throw classify(e, interruption);
        }
    }

    private static QueryError classify(RuntimeException e, Interruption interruption) {
        QueryException.Kind kind = e instanceof QueryException q ? q.kind() : null;
        if (kind == QueryException.Kind.TIMEOUT || interruption.isExpired()) {
            return new QueryError(QueryError.Type.TIMEOUT, "the query timed out after " + LogQuery.TIMEOUT.toSeconds()
                + "s; shorten the range or narrow the stream selector", e);
        }
        if (kind == QueryException.Kind.CANCELED || interruption.isCanceled()) {
            return new QueryError(QueryError.Type.CANCELED, "the request was canceled", e);
        }
        boolean isEvaluation = kind != null && !(e.getCause() instanceof StoreException);
        return new QueryError(isEvaluation ? QueryError.Type.EXECUTION : QueryError.Type.INTERNAL, String.valueOf(e.getMessage()), e);
    }
}
