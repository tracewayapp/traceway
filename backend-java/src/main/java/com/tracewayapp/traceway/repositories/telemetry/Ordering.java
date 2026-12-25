package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.Page;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** Sorting in Java what the embedded stores do not sort in SQL. */
public final class Ordering {
    private Ordering() {}

    /**
     * The largest first, or the smallest first. For ascending order the Go server negates its comparison, which also turns
     * rows that tie around, and a page must cut the same rows here.
     */
    static <T> List<T> largestFirst(List<T> rows, Comparator<T> ascending, boolean smallestFirst) {
        if (smallestFirst) {
            Collections.reverse(rows);
            rows.sort(ascending);
        } else {
            rows.sort(ascending.reversed());
        }
        return rows;
    }
}
