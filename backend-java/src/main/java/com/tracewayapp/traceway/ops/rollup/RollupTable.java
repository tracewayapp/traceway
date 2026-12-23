package com.tracewayapp.traceway.ops.rollup;

import com.tracewayapp.traceway.telemetry.store.HistogramDimensions;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

/** The rollups whose rows live long enough to be worth repairing; the others expire within 30 days. */
enum RollupTable {
    POINTS_HOURLY("metric_points_1h", Kind.POINTS),
    POINTS_DAILY("metric_points_1d", Kind.POINTS),
    HISTOGRAMS_HOURLY("metric_histograms_1h", Kind.HISTOGRAMS),
    HISTOGRAMS_DAILY("metric_histograms_1d", Kind.HISTOGRAMS);

    private enum Kind {
        POINTS("project_id, name, recorded_at", "min_val, max_val, sum_val, count_val",
                "minMergeState(min_val), maxMergeState(max_val), sumMergeState(sum_val), countMergeState(count_val)"),
        /** The weights are written as the rollup views write them, so a row from before that column existed keeps its weight. */
        HISTOGRAMS("project_id, name, recorded_at, " + String.join(", ", HistogramDimensions.COLUMNS),
                "cnt, total, min_val, max_val, zero_cnt, buckets, weight_squares",
                "sum(cnt), sum(total), min(min_val), max(max_val), sum(zero_cnt), sumMap(buckets.1, buckets.2),"
                        + " sum(if(weight_squares > 0, weight_squares, cnt * 1000))");

        private final String keys;
        private final String columns;
        private final String merged;

        Kind(String keys, String columns, String merged) {
            this.keys = keys;
            this.columns = columns;
            this.merged = merged;
        }
    }

    static final String UNSORTED = "tags != mapSort(tags)";
    /** One day, as the server counts days. toDate keeps the primary key and the partition's index usable. */
    static final String ON_DAY = "toDate(recorded_at) = toDate(?)";

    private static final String STAGED = "_tagrepair_";
    /** The first staged day, as the name of a staging table ends. */
    private static final DateTimeFormatter SINCE = DateTimeFormatter.BASIC_ISO_DATE;

    private final String table;
    private final Kind kind;

    RollupTable(String table, Kind kind) {
        this.table = table;
        this.kind = kind;
    }

    /** What a complete staging table holds, read back from its name. */
    record Staged(String name, String partition, LocalDate since) {}

    String table() {
        return table;
    }

    String view() {
        return table + "_mv";
    }

    /** Where the merged copies are built before they are published under a staging name. */
    String build() {
        return table + "_tagbuild";
    }

    String stagedPrefix() {
        return table + STAGED;
    }

    Staged staged(String partition, LocalDate since) {
        return new Staged(stagedPrefix() + partition + "_" + SINCE.format(since), partition, since);
    }

    /** @throws IllegalStateException for a name without a first day, which could not bound the delete */
    Staged staged(String name) {
        String suffix = name.substring(stagedPrefix().length());
        int cut = suffix.lastIndexOf('_');
        if (cut > 0) {
            try {
                return new Staged(name, suffix.substring(0, cut), LocalDate.parse(suffix.substring(cut + 1), SINCE));
            } catch (DateTimeException e) {
                // Refused below, like a name without a day.
            }
        }
        throw new IllegalStateException("staging table " + name + " is not named <partition>_<first day>");
    }

    /** Merges the unsorted rows of one partition and day into the build table. */
    String merge() {
        return "INSERT INTO " + build() + " (" + kind.keys + ", tags, " + kind.columns + ") SELECT " + kind.keys
                + ", mapSort(tags) AS sorted_tags, " + kind.merged + " FROM " + table + " WHERE _partition_id = ? AND " + ON_DAY
                + " AND " + UNSORTED + " GROUP BY " + kind.keys + ", sorted_tags";
    }
}
