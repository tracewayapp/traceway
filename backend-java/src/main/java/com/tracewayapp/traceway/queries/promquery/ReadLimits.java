package com.tracewayapp.traceway.queries.promquery;

/**
 * How much one query may read.
 *
 * @param samples from storage, over all of its selectors
 * @param metadataSeries a label or series lookup collects; past it the answer is cut short with a warning
 */
record ReadLimits(int samples, int metadataSeries) {
    static final ReadLimits DEFAULT = new ReadLimits(5_000_000, 100_000);
    /** One selector may read this many, so {@code {job="x"}} over thousands of metrics is refused instead of read. */
    static final int METRICS_PER_SELECTOR = 200;
    static final int SERIES_PER_SELECTOR = 10_000;

    /** A query that asks for more than it may read. */
    static final class Exceeded extends RuntimeException {
        Exceeded(String message) {
            super(message, null, false, false);
        }
    }

    Exceeded tooManySamples() {
        return new Exceeded("the query reads more than " + samples
            + " samples; shorten the range, raise the step or add label matchers");
    }
}
