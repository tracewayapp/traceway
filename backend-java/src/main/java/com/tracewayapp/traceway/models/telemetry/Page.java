package com.tracewayapp.traceway.models.telemetry;

import java.util.List;
import java.util.function.Function;

/** One page of rows and how many there are in all. */
public record Page<T>(List<T> rows, long total) {
    /** Which page of how many rows was asked for. */
    public record Request(long number, int size) {
        /** Negative for a page before the first. */
        public long offset() {
            return (number - 1) * size;
        }
    }

    public <R> Page<R> map(Function<T, R> shown) {
        return new Page<>(rows.stream().map(shown).toList(), total);
    }

    /** Cuts a page out of sorted rows; past the end it is empty. */
    public static <T> List<T> cut(List<T> rows, Request page) {
        int from = (int) Math.min(page.offset(), rows.size());
        return rows.subList(from, (int) Math.min(from + (long) page.size(), rows.size()));
    }
}
