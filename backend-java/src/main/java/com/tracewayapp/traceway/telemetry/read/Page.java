package com.tracewayapp.traceway.telemetry.read;

import java.util.List;

/** One page of rows and how many there are in all. Null rows are the JSON {@code null} the API answers for none. */
public record Page<T>(List<T> rows, long total) {
    /** Which page of how many rows was asked for. */
    public record Request(int number, int size) {
        /** Negative for a page before the first. */
        public long offset() {
            return (number - 1L) * size;
        }
    }

    /** Cuts a page out of sorted rows; past the end it is empty, and no rows at all stay null. */
    static <T> List<T> cut(List<T> rows, Request page) {
        if (rows.isEmpty()) {
            return null;
        }
        int from = (int) Math.min(page.offset(), rows.size());
        return rows.subList(from, (int) Math.min(from + (long) page.size(), rows.size()));
    }
}
