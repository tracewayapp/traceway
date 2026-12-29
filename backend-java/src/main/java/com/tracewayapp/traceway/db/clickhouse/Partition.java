package com.tracewayapp.traceway.db.clickhouse;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.Set;

/**
 * How a table is partitioned: by the day or the month of the time in one of its columns.
 *
 * <p>ClickHouse refuses a synchronous insert into too many partitions, but checks an async one as part of its whole flush,
 * which mixes many requests' rows. That check is therefore off for async inserts and every insert is held to the same limit
 * here instead. The times come from clients: without a limit, one request could write a part into thousands of partitions.
 */
public record Partition(String column, boolean monthly) {
    /** ClickHouse's default {@code max_partitions_per_insert_block}. */
    public static final int MAX_PER_INSERT = 100;
    private static final long NANOS_PER_DAY = 86_400_000_000_000L;

    /** The rows will never fit into one insert, so this is no failure worth retrying. */
    public static final class TooManyPartitionsException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        TooManyPartitionsException() {
            super("chdb: one insert would write rows into more than " + MAX_PER_INSERT + " partitions");
        }
    }

    public static Partition daily(String column) {
        return new Partition(column, false);
    }

    public static Partition monthly(String column) {
        return new Partition(column, true);
    }

    private long key(Instant time) {
        LocalDate day = time.atOffset(ZoneOffset.UTC).toLocalDate();
        return monthly ? day.getYear() * 12L + day.getMonthValue() : day.toEpochDay();
    }

    /** Counts the partitions one insert writes to. */
    final class Guard {
        private final Set<Long> seen = new HashSet<>();
        private long lastDay = -1;

        void add(Instant time) {
            if (seen.add(key(time)) && seen.size() > MAX_PER_INSERT) {
                throw new TooManyPartitionsException();
            }
        }

        /** @param nanos unsigned nanoseconds since the epoch; most rows of an upload are of one day */
        void add(long nanos) {
            long day = Long.divideUnsigned(nanos, NANOS_PER_DAY);
            if (day != lastDay) {
                lastDay = day;
                add(Instant.EPOCH.plus(day, ChronoUnit.DAYS));
            }
        }
    }
}
