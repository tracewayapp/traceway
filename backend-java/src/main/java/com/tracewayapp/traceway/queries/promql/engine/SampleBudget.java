package com.tracewayapp.traceway.queries.promql.engine;

/** Counts the samples a query holds at once and stops it at the limit. */
final class SampleBudget {
    private final int max;
    int current;

    SampleBudget(int max) {
        this.max = max;
    }

    void add(int samples) {
        current += samples;
        check();
    }

    void check() {
        require(current);
    }

    void require(long samples) {
        if (samples > max) {
            throw new QueryException(QueryException.Kind.TOO_MANY_SAMPLES,
                "query processing would load too many samples into memory in query execution");
        }
    }
}
