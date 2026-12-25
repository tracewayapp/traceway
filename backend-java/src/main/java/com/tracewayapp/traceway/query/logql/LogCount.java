package com.tracewayapp.traceway.query.logql;

import java.util.List;

/**
 * Counts lines and their bytes per bucket. Bucket k holds the lines after {@code origin + (k-1) * width} up to
 * {@code origin + k * width}, all in nanoseconds.
 *
 * @param maxLines matching lines read, and {@code maxRows} the rows returned
 * @param maxGroupBytes of all group values together
 */
public record LogCount(LogFilter filter, long origin, long width, List<LogField> groupBy, long maxLines, int maxRows, int maxGroupBytes) {
    /** A wider value ends the count. */
    public static final int MAX_LABEL_BYTES = 256;

    /** @param values one per grouping field, as stored */
    public record Row(long bucket, List<String> values, long lines, long bytes) {}

    /** The group values do not fit the memory they may take. */
    public static final class TooWideException extends RuntimeException {
        public TooWideException() {
            super("LogQL group values exceed the memory budget", null, false, false);
        }
    }
}
