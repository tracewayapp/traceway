package com.tracewayapp.traceway.services.rollup;

import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import com.tracewayapp.traceway.repositories.telemetry.clickhouse.ClickHouseSql;
import com.tracewayapp.traceway.repositories.telemetry.clickhouse.RollupTable;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * Deletes the unsorted rows a staging table holds copies of, and returns once the partition has none of them left.
 *
 * <p>The delete runs as a background mutation that is polled, not waited on in one query: a large partition takes longer than the
 * connection waits. The count of rows left is what decides, since a mutation can be invisible for a moment on a replicated table,
 * and dropping the staging table while unsorted rows remain would merge them a second time.
 */
final class UnsortedDelete {
    static final Duration MAX_POLL = Duration.ofSeconds(2);
    private static final int TRIES = 3;
    private static final int FAILED_POLLS = 30;
    /**
     * A part that does not fit the free space is skipped without an error, so a mutation that stops making progress is the only
     * sign of a full disk.
     */
    private static final Duration STALL = Duration.ofMinutes(30);
    /**
     * The server keeps the command of a mutation as it formats it, which differs from one version to the next, so the repair's
     * deletes are found by two pieces of it.
     */
    private static final String MINE = "database = currentDatabase() AND table = ? AND position(command, ?) > 0"
            + " AND position(command, 'mapSort(tags)') > 0";

    private final ClickHouseSql clickHouseSql;
    private final RollupTable table;
    private final RollupTable.Staged staged;
    private final List<LocalDate> days;
    private final RollupRepair.Guard guard;
    private final String marker;

    UnsortedDelete(ClickHouseSql clickHouseSql, RollupTable table, RollupTable.Staged staged, List<LocalDate> days,
            RollupRepair.Guard guard) {
        this.clickHouseSql = clickHouseSql;
        this.table = table;
        this.staged = staged;
        this.days = days;
        this.guard = guard;
        this.marker = "IN PARTITION ID '" + staged.partition() + "'";
    }

    /** @param failure why the server could not run it so far, or "" */
    private record Progress(long running, long parts, String failure) {}

    void run() {
        Stopwatch started = new Stopwatch();
        Stopwatch sinceProgress = new Stopwatch();
        Stopwatch sinceLog = new Stopwatch();
        Duration poll = Duration.ofMillis(50);
        int issued = 0;
        int failedPolls = 0;
        long lastParts = 0;
        while (true) {
            Progress now = progress();
            Monitoring.metric("traceway.rollup_repair.delete_parts_to_do", now.parts(), Map.of("table", table.table()));
            failedPolls = now.failure().isEmpty() ? 0 : failedPolls + 1;
            if (failedPolls > FAILED_POLLS) {
                kill();
                throw new IllegalStateException("the mutation keeps failing: " + now.failure());
            }
            if (now.running() == 0) {
                long left = unsorted();
                if (left == 0) {
                    return;
                }
                if (++issued > TRIES) {
                    throw new IllegalStateException("%d unsorted rows are left after %d deletes: something still writes them"
                            .formatted(left, TRIES));
                }
                clickHouseSql.execute(Sql.of("ALTER TABLE " + table
                        .table() + " DELETE " + marker + " WHERE " + RollupTable.UNSORTED
                        + " AND toDate(recorded_at) >= toDate('" + staged.since() + "') SETTINGS mutations_sync = 0"));
                lastParts = 0;
                sinceProgress = new Stopwatch();
            } else {
                if (now.parts() != lastParts) {
                    lastParts = now.parts();
                    sinceProgress = new Stopwatch();
                }
                if (sinceProgress.passed(STALL)) {
                    kill();
                    throw new IllegalStateException(("the mutation made no progress for 30m0s with %d parts to do: check the free"
                            + " disk space").formatted(now.parts()));
                }
                if (sinceLog.passed(RollupRepair.PROGRESS_EVERY)) {
                    sinceLog = new Stopwatch();
                    RepairLog.info("delete_running", "table", table.table(), "partition", staged.partition(), "parts_to_do",
                            now.parts(), "elapsed_ms", started.millis());
                }
            }
            guard.pause(poll);
            poll = poll.multipliedBy(2).compareTo(MAX_POLL) < 0 ? poll.multipliedBy(2) : MAX_POLL;
        }
    }

    private Progress progress() {
        return clickHouseSql.first(Sql.of("SELECT countIf(NOT is_done) AS running, toUInt64(sumIf(parts_to_do, NOT is_done)) AS parts,"
                + " anyIf(latest_fail_reason, NOT is_done AND latest_fail_reason != '') AS failure FROM system.mutations WHERE "
                + MINE, table.table(), marker), row -> new Progress(row.number("running"), row.number("parts"), row.text("failure")));
    }

    /** A mutation that cannot finish would hold up every later one on the table. */
    private void kill() {
        try {
            clickHouseSql.execute(Sql.of("KILL MUTATION WHERE " + MINE, table.table(), marker));
        } catch (RuntimeException e) {
            // What stopped the repair is reported by the caller.
        }
    }

    private long unsorted() {
        long left = 0;
        for (LocalDate day : days) {
            left += clickHouseSql.number(Sql.of("SELECT count() AS unsorted FROM " + table
                    .table() + " WHERE _partition_id = ? AND "
                    + RollupTable.ON_DAY + " AND " + RollupTable.UNSORTED
                    + " SETTINGS max_execution_time = 0, select_sequential_consistency = 1", staged.partition(), day.toString()));
        }
        return left;
    }
}
