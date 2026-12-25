package com.tracewayapp.traceway.services.moveover;

import com.tracewayapp.traceway.db.Db;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Which days of which table are copied, in the main database, so a stopped move-over continues where it was. */
interface MoveOverProgress {
    enum State {
        STARTED, DONE;

        String text() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** @param rows how many source rows went through; 0 for a day that just started */
    record Day(String table, LocalDate day, State state, long rows) {}

    List<Day> find();

    void save(Day day);

    /** v2_move_over_days. */
    final class Sql implements MoveOverProgress {
    private final JdbcClient jdbc;
    private final Db db;

    Sql(JdbcClient jdbc, Db db) {
        this.jdbc = jdbc;
        this.db = db;
    }

        @Override
        public List<Day> find() {
            return db.transaction(() -> jdbc.sql(
                            "SELECT source_table, day, state, moved_rows FROM v2_move_over_days ORDER BY day DESC, source_table")
                    .query((row, _) -> new Day(row.getString("source_table"), LocalDate.parse(row.getString("day")),
                            row.getString("state").equals(State.DONE.text()) ? State.DONE : State.STARTED, row.getLong("moved_rows")))
                    .list());
        }

        @Override
        public void save(Day day) {
            db.transaction(() -> jdbc.sql("""
                            INSERT INTO v2_move_over_days (source_table, day, state, moved_rows, updated_at)
                            VALUES (:table, :day, :state, :rows, :updatedAt)
                            ON CONFLICT (source_table, day) DO UPDATE
                            SET state = excluded.state, moved_rows = excluded.moved_rows, updated_at = excluded.updated_at""")
                    .param("table", day.table())
                    .param("day", day.day().toString())
                    .param("state", day.state().text())
                    .param("rows", day.rows())
                    .param("updatedAt", Instant.now())
                    .update());
        }
    }
}
