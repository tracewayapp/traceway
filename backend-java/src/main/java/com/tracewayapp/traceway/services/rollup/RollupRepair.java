package com.tracewayapp.traceway.services.rollup;

import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import com.tracewayapp.traceway.repositories.telemetry.clickhouse.ClickHouseSql;
import com.tracewayapp.traceway.repositories.telemetry.clickhouse.RollupTable;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.regex.Pattern;

/**
 * One pass that merges the rollup rows written before tags were sorted. They hold one series under several key orders and stay
 * until they expire: a year in the hourly rollups, for good in the daily ones.
 *
 * <p>Nothing is rewritten in place. The merged copies of a partition's unsorted rows are built in a scratch table, which is then
 * renamed to a staging name ({@link RollupTable.Staged}): that name existing is the record that the copies are complete, and it
 * tells the first day they cover. From there every step can be repeated. Moving the partition puts the copies into the rollup at
 * once and leaves the staging table empty, so a second move adds nothing; the delete names the unsorted rows from that day on by
 * what they are; and the staging table is dropped last. A pass that dies anywhere is picked up by the next one without a row
 * lost or counted twice.
 *
 * <p>A pass reads the last year, today first, and every read is one day of a rollup: a scan of a whole table does not end before
 * the connection gives up on a large installation. Older unsorted rows stay as they are, so the delete stops at the first staged
 * day: an older row of the same partition has no merged copy.
 *
 * <p>On a replicated table a read can miss a part another replica wrote a moment ago. The counts that decide something are
 * therefore read with sequential consistency, and the staging table is dropped only once such a count finds it empty.
 *
 * <p>All of this holds only while nothing writes unsorted rows, which is what the sorted rollup views guarantee.
 */
final class RollupRepair {
    private static final Pattern PARTITION = Pattern.compile("[0-9A-Za-z_-]+");
    /** A repair may take longer than a page may. */
    private static final String UNHURRIED = " SETTINGS max_execution_time = 0";
    /** For a count that has to see what every replica wrote; no effect on a plain MergeTree. */
    private static final String CONSISTENT = UNHURRIED + ", select_sequential_consistency = 1";
    private static final Map<String, String> MERGE_SETTINGS =
            Map.of("max_execution_time", "0", "max_bytes_before_external_group_by", Integer.toString(512 << 20));
    private static final int MOVE_TRIES = 5;
    /** A mutation reserves 1.1 times the part it rewrites, and several parts are rewritten at once. */
    private static final long SPACE_FACTOR = 2;
    static final Duration PROGRESS_EVERY = Duration.ofSeconds(30);

    /** Asked before every step that changes data; throws once the caller may no longer change any. */
    @FunctionalInterface
    interface Guard {
        void before(String step);

        /** Waits, or throws when the server stops in the meantime. */
        default void pause(Duration time) {
            try {
                Thread.sleep(time);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException("the repair was interrupted");
            }
        }
    }

    /** @param skipped the partitions left for a later pass, each with the reason */
    record Report(int partitions, long rowsBefore, long rowsAfter, List<String> skipped) {}

    record Day(LocalDate day, long rows) {}

    /** A partition with work in it: the days with unsorted rows, oldest first, or what an interrupted pass left staged. */
    private static final class Work {
        final RollupTable table;
        final String partition;
        final List<Day> days = new ArrayList<>();
        RollupTable.Staged staged;

        Work(RollupTable table, String partition) {
            this.table = table;
            this.partition = partition;
        }

        long rows() {
            return days.stream().mapToLong(Day::rows).sum();
        }
    }

    private static final class Pending {
        int partitions;
        long rows;
    }

    private final ClickHouseSql clickHouseSql;
    private final Guard guard;
    private final Map<RollupTable, Pending> pending = new EnumMap<>(RollupTable.class);
    private final List<String> skipped = new ArrayList<>();
    private int partitions;
    private long rowsBefore;
    private long rowsAfter;
    /** The server's date: the newest day a pass reads. */
    private LocalDate today;

    RollupRepair(ClickHouseSql clickHouseSql, Guard guard) {
        this.clickHouseSql = clickHouseSql;
        this.guard = guard;
    }

    Report run() {
        Stopwatch pass = new Stopwatch();
        try {
            List<Work> work = plan();
            RepairLog.info("pass_started", "partitions", work.size(), "rows", work.stream().mapToLong(Work::rows).sum());
            for (int i = 0; i < work.size(); i++) {
                Work item = work.get(i);
                try {
                    repair(item, (i + 1) + "/" + work.size());
                } catch (CancellationException e) {
                    throw e;
                } catch (RuntimeException e) {
                    throw new IllegalStateException(item.table.table() + " partition " + item.partition + ": " + e.getMessage(), e);
                }
            }
        } catch (RuntimeException e) {
            Monitoring.metric("traceway.rollup_repair.pass_ms", pass.millis());
            Monitoring.count("traceway.rollup_repair.failures", 1, Map.of());
            RepairLog.warning("pass_failed", "partitions_done", partitions, "partitions_skipped", skipped.size(), "rows_in",
                    rowsBefore, "rows_out", rowsAfter, "took_ms", pass.millis(), "error", e.getMessage());
            throw e;
        }
        Monitoring.metric("traceway.rollup_repair.pass_ms", pass.millis());
        RepairLog.info("pass_finished", "partitions_done", partitions, "partitions_skipped", skipped.size(), "rows_in",
                rowsBefore, "rows_out", rowsAfter, "took_ms", pass.millis());
        return new Report(partitions, rowsBefore, rowsAfter, List.copyOf(skipped));
    }

    private void reportPending(RollupTable table) {
        Map<String, String> tags = Map.of("table", table.table());
        Monitoring.metric("traceway.rollup_repair.partitions_pending", pending.get(table).partitions, tags);
        Monitoring.metric("traceway.rollup_repair.rows_pending", pending.get(table).rows, tags);
    }

    private void settled(Work item) {
        Pending left = pending.get(item.table);
        left.partitions--;
        left.rows = Math.max(0, left.rows - item.rows());
        reportPending(item.table);
    }

    private List<Work> plan() {
        today = LocalDate.parse(clickHouseSql.first(Sql.of("SELECT toString(today()) AS today"), row -> row.text("today")));
        List<Work> work = new ArrayList<>();
        for (RollupTable table : RollupTable.values()) {
            requireSortedView(table);
            Stopwatch scan = new Stopwatch();
            List<Work> items = scan(table);
            Pending left = new Pending();
            left.partitions = items.size();
            left.rows = items.stream().mapToLong(Work::rows).sum();
            pending.put(table, left);
            work.addAll(items);
            reportPending(table);
            RepairLog.info("table_scanned", "table", table.table(), "partitions", left.partitions, "rows", left.rows,
                    "took_ms", scan.millis());
        }
        return work;
    }

    private void requireSortedView(RollupTable table) {
        if (clickHouseSql.number(Sql.of("SELECT count() AS views FROM system.tables WHERE database = currentDatabase() AND name = ?"
                + " AND position(as_select, 'mapSort(') > 0", table.view())) == 0) {
            throw new IllegalStateException(table.view() + " does not sort tags, so rows of " + table.table()
                    + " cannot be merged safely");
        }
    }

    /** The days from today back to first, today first. */
    private List<LocalDate> daysBackTo(LocalDate first) {
        return first.isAfter(today) ? List.of() : first.datesUntil(today.plusDays(1)).toList().reversed();
    }

    /** The partitions with work in them: those left staged, and those with unsorted rows in the last year, the newest first. */
    private List<Work> scan(RollupTable table) {
        Map<String, Work> found = new LinkedHashMap<>();
        for (String name : clickHouseSql.list(Sql.of("SELECT name FROM system.tables WHERE database = currentDatabase()"
                + " AND startsWith(name, ?) ORDER BY name", table.stagedPrefix()), row -> row.text("name"))) {
            RollupTable.Staged staged = table.staged(name);
            Work item = found.computeIfAbsent(staged.partition(), partition -> new Work(table, partition));
            if (item.staged != null) {
                throw new IllegalStateException("partition " + staged.partition() + " is staged twice, in " + item.staged.name()
                        + " and " + name);
            }
            item.staged = staged;
        }
        List<LocalDate> days = daysBackTo(today.minusYears(1));
        Stopwatch sinceLog = new Stopwatch();
        long total = 0;
        for (int i = 0; i < days.size(); i++) {
            LocalDate day = days.get(i);
            guard.pause(Duration.ZERO);
            total += clickHouseSql.list(Sql.of("SELECT _partition_id AS partition, count() AS unsorted FROM " + table.table()
                    + " WHERE " + RollupTable.ON_DAY + " AND " + RollupTable.UNSORTED + " GROUP BY partition ORDER BY partition DESC"
                    + UNHURRIED, day.toString()), row -> {
                found.computeIfAbsent(row.text("partition"), partition -> new Work(table, partition)).days
                        .addFirst(new Day(day, row.number("unsorted")));
                return row.number("unsorted");
            }).stream().mapToLong(Long::longValue).sum();
            if (sinceLog.passed(PROGRESS_EVERY)) {
                sinceLog = new Stopwatch();
                RepairLog.info("scan_running", "table", table.table(), "day", day, "position", (i + 1) + "/" + days.size(),
                        "rows", total);
            }
        }
        return List.copyOf(found.values());
    }

    private void repair(Work item, String position) {
        RollupTable table = item.table;
        if (!PARTITION.matcher(item.partition).matches()) {
            throw new IllegalStateException("unexpected partition id \"" + item.partition + "\"");
        }
        Stopwatch total = new Stopwatch();
        RollupTable.Staged staged = item.staged;
        // What the delete has to leave empty: the staged days when they are known, every day from the first one when an earlier
        // pass staged them.
        List<LocalDate> days;
        long before = 0;
        long after = 0;
        if (staged == null) {
            String reason = lackOfSpace(table, item.partition);
            if (reason != null) {
                skipped.add(table.table() + " partition " + item.partition + ": " + reason);
                Monitoring.count("traceway.rollup_repair.partitions_skipped", 1, Map.of("table", table.table()));
                RepairLog.warning("partition_skipped", "table", table.table(), "partition", item.partition, "position", position,
                        "reason", reason);
                settled(item);
                return;
            }
            days = item.days.stream().map(Day::day).toList();
            staged = table.staged(item.partition, days.getFirst());
            after = stage(item, staged);
            before = item.rows();
            rowsBefore += before;
            rowsAfter += after;
        } else {
            days = daysBackTo(staged.since());
            RepairLog.info("partition_resumed", "table", table.table(), "partition", item.partition, "position", position,
                    "since", staged.since());
        }
        long stageMillis = total.millis();

        guard.before("move");
        move(table, staged);
        long moveMillis = total.millis() - stageMillis;
        guard.before("delete");
        try {
            new UnsortedDelete(clickHouseSql, table, staged, days, guard).run();
        } catch (CancellationException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalStateException("deleting the unsorted rows: " + e.getMessage(), e);
        }
        long deleteMillis = total.millis() - stageMillis - moveMillis;
        guard.before("drop");
        // Once more, now that the delete has given every replica time to see the copies.
        move(table, staged);
        clickHouseSql.execute(Sql.of("DROP TABLE IF EXISTS " + staged.name() + " SYNC"));

        partitions++;
        Map<String, String> tags = Map.of("table", table.table());
        Monitoring.count("traceway.rollup_repair.partitions_done", 1, tags);
        Monitoring.count("traceway.rollup_repair.rows_merged", before, tags);
        Monitoring.count("traceway.rollup_repair.rows_written", after, tags);
        long totalMillis = total.millis();
        Map.of("stage", stageMillis, "move", moveMillis, "delete", deleteMillis, "total", totalMillis).forEach((step, millis) ->
                Monitoring.metricMax("traceway.rollup_repair.partition_ms", millis, Map.of("table", table.table(), "step", step)));
        settled(item);
        RepairLog.info("partition_done", "table", table.table(), "partition", item.partition, "position", position, "rows_in", before,
                "rows_out", after, "stage_ms", stageMillis, "move_ms", moveMillis, "delete_ms", deleteMillis, "took_ms", totalMillis);
    }

    /** Puts the merged copies into the rollup, again and again until the staging table is empty. */
    private void move(RollupTable table, RollupTable.Staged staged) {
        for (int attempt = 1; ; attempt++) {
            try {
                clickHouseSql.execute(Sql.of("ALTER TABLE " + staged.name() + " MOVE PARTITION ID '" + staged.partition()
                        + "' TO TABLE " + table.table()));
            } catch (RuntimeException e) {
                throw new IllegalStateException("moving the merged rows in: " + e.getMessage(), e);
            }
            long left = clickHouseSql.number(Sql.of("SELECT count() AS copies FROM " + staged.name() + CONSISTENT));
            if (left == 0) {
                return;
            }
            if (attempt == MOVE_TRIES) {
                throw new IllegalStateException("%d merged rows are still in %s after %d moves, the table is kept"
                        .formatted(left, staged.name(), attempt));
            }
            guard.pause(UnsortedDelete.MAX_POLL);
        }
    }

    /** Names the disk that is too full to rewrite the partition's parts, or null. Object storage reports no limit. */
    private String lackOfSpace(RollupTable table, String partition) {
        return clickHouseSql.list(Sql.of("SELECT parts.disk_name AS disk, max(parts.bytes_on_disk) AS largest,"
                + " any(disks.unreserved_space) AS unreserved FROM system.parts AS parts"
                + " INNER JOIN system.disks AS disks ON disks.name = parts.disk_name WHERE parts.database = currentDatabase()"
                + " AND parts.table = ? AND parts.partition_id = ? AND parts.active GROUP BY parts.disk_name", table.table(), partition),
                row -> {
                    long needed = row.number("largest") * SPACE_FACTOR;
                    long free = row.number("unreserved");
                    return Long.compareUnsigned(free, needed) >= 0 ? null
                            : "disk %s has %d MB free, rewriting its parts needs about %d MB".formatted(row.text("disk"), free >> 20,
                                    needed >> 20);
                }).stream().findFirst().orElse(null);
    }

    /** Builds the merged copies of the partition's unsorted rows, a day per INSERT, which bounds the GROUP BY. */
    private long stage(Work item, RollupTable.Staged staged) {
        RollupTable table = item.table;
        clickHouseSql.execute(Sql.of("DROP TABLE IF EXISTS " + table.build() + " SYNC"));
        clickHouseSql.execute(Sql.of("CREATE TABLE " + table.build() + " AS " + table.table()));
        Map<String, String> tags = Map.of("table", table.table());
        long after = 0;
        for (int i = 0; i < item.days.size(); i++) {
            Day day = item.days.get(i);
            guard.before("stage");
            Stopwatch batch = new Stopwatch();
            try {
                clickHouseSql.execute(Sql.of(table.merge(), item.partition, day.day().toString()), MERGE_SETTINGS);
            } catch (RuntimeException e) {
                throw new IllegalStateException("merging " + day.day() + ": " + e.getMessage(), e);
            }
            long written = clickHouseSql.number(Sql.of("SELECT count() AS copies FROM " + table.build() + CONSISTENT));
            Monitoring.count("traceway.rollup_repair.batches", 1, tags);
            Monitoring.metricMax("traceway.rollup_repair.batch_ms", batch.millis(), tags);
            reportPending(table);
            RepairLog.info("batch_merged", "table", table.table(), "partition", item.partition, "batch", day.day(), "position",
                    (i + 1) + "/" + item.days.size(), "rows_in", day.rows(), "rows_out", written - after, "took_ms", batch.millis());
            after = written;
        }
        guard.before("publish");
        clickHouseSql.execute(Sql.of("RENAME TABLE " + table.build() + " TO " + staged.name()));
        return after;
    }
}
