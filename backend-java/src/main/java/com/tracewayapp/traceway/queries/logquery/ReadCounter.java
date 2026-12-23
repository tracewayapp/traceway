package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.QueryError;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.time.Duration;

/** Counts the lines a query reads and ends it past the limit. */
final class ReadCounter {
    private final long started = System.nanoTime();
    private final int maxLines;
    private long lines;
    private long bytes;

    ReadCounter(int maxLines) {
        this.maxLines = maxLines;
    }

    long lines() {
        return lines;
    }

    void add(LogLine line) {
        add(1, GoStrings.utf8Length(line.body()));
    }

    void add(long moreLines, long moreBytes) {
        lines += moreLines;
        bytes += moreBytes;
        if (lines > maxLines) {
            throw QueryError.execution("the query would read more than " + maxLines
                + " log lines; shorten the range or narrow the stream selector");
        }
    }

    LogStats stats() {
        return new LogStats(lines, bytes, Duration.ofNanos(System.nanoTime() - started));
    }
}
