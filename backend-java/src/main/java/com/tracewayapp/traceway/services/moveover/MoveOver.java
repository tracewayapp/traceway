package com.tracewayapp.traceway.services.moveover;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.repositories.telemetry.LegacyRepository;
import com.tracewayapp.traceway.repositories.telemetry.LegacyTable;
import com.tracewayapp.traceway.services.moveover.MoveOverProgress.Day;
import com.tracewayapp.traceway.services.moveover.MoveOverProgress.State;
import com.tracewayapp.traceway.util.Strings;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Copies history from the tables V2 replaced into the V2 tables. It runs inside the server because a second process cannot
 * open an embedded telemetry file. Days are copied newest first, tables in their order within a day, and each finished day of
 * a table is recorded, so a pass can stop at any time and the next one continues there.
 *
 * @param oldest the last day to copy, null for all of them; what is older stays in the old tables
 */
record MoveOver(LegacyRepository legacy, V2Repositories target, MoveOverProgress progress, Clock clock, int pageSize, int workers,
                LocalDate oldest) {
    static final int PAGE_SIZE = 20_000;

    private record Days(LocalDate oldest, LocalDate newest) {
        boolean contains(LocalDate day) {
            return !day.isBefore(oldest) && !day.isAfter(newest);
        }
    }

    private record TableDay(String table, LocalDate day) {}

    static void log(String format, Object... args) {
        Log.info("move-over: " + format, args);
    }

    /** Returns when every day is copied and throws when a read or a write fails, or once the server is stopping. */
    void run(BooleanSupplier stopping) {
        Cancellation cancellation = new Cancellation(stopping);
        cancellation.check();
        Map<TableDay, State> states = new HashMap<>();
        for (Day saved : progress.find()) {
            states.put(new TableDay(saved.table(), saved.day()), saved.state());
        }
        Map<LegacyTable, Days> held = new EnumMap<>(LegacyTable.class);
        for (LegacyTable table : LegacyTable.values()) {
            legacy.findBounds(table).ifPresent(bounds -> held.put(table, new Days(day(bounds.from()), day(bounds.to()))));
        }
        if (held.isEmpty()) {
            log("the old tables are empty, nothing to move");
            return;
        }
        LocalDate newest = held.values().stream().map(Days::newest).max(LocalDate::compareTo).orElseThrow();
        LocalDate first = held.values().stream().map(Days::oldest).min(LocalDate::compareTo).orElseThrow();
        LocalDate last = oldest != null && oldest.isAfter(first) ? oldest : first;
        log("starting pass from %s back to %s with %d workers", newest, last, workers);
        DayQueue.run(newest, last, workers, cancellation, day -> {
            for (LegacyTable table : LegacyTable.values()) {
                State state = states.get(new TableDay(table.source(), day));
                if (held.containsKey(table) && held.get(table).contains(day) && state != State.DONE) {
                    cancellation.check();
                    copy(cancellation, table, day, state == State.STARTED);
                }
            }
        });
        log("done, every day from %s back to %s is in the V2 tables", newest, last);
    }

    private void copy(Cancellation cancellation, LegacyTable table, LocalDate day, boolean resumed) {
        progress.save(new Day(table.source(), day, State.STARTED, 0));
        Instant began = clock.instant();
        log("%s %s: starting (resumed=%s)", day, table.source(), resumed);
        long rows = new DayCopy(this, cancellation, table, day, resumed).run();
        progress.save(new Day(table.source(), day, State.DONE, rows));
        log("%s %s: %d rows in %s", day, table.source(), rows, Strings.duration(Duration.between(began, clock.instant())));
    }

    private static LocalDate day(Instant time) {
        return time.atOffset(ZoneOffset.UTC).toLocalDate();
    }
}
