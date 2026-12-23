package com.tracewayapp.traceway.queries.logquery;

/** One step of a pipeline. */
interface Stage {
    /** The line as this stage leaves it, null when it drops the line. Labels are changed in place. */
    String apply(String line, long nanos, LineLabels labels);

    /** Whether it can put text of the line into labels, which a later label filter then searches. */
    default boolean exposesLine() {
        return false;
    }
}
