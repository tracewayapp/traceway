package com.tracewayapp.traceway.services.rollup;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.db.ClickHouseSchema;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import com.tracewayapp.traceway.repositories.telemetry.clickhouse.ClickHouseSql;
import com.tracewayapp.traceway.repositories.telemetry.clickhouse.RollupTable;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@EnabledIfEnvironmentVariable(named = "TEST_CLICKHOUSE_URL", matches = ".+")
class RollupRepairLiveTest {
    private static final UUID PROJECT = UUID.fromString("5b8e1a2f-3c4d-4e5f-8a9b-0c1d2e3f4a5b");
    private static final int DAYS = 40;
    private ClickHouseSchema schema;
    private Parts parts;

    @BeforeEach
    void write() throws IOException {
        schema = new ClickHouseSchema();
        parts = schema.parts;
        for (String table : List.of("metric_points_1h", "metric_points_1d")) {
            // Every day of forty holds one series under two key orders, and one of them sorted.
            for (String tags : List.of("map('a', '1', 'b', '2')", "map('b', '2', 'a', '1')", "map('b', '2', 'a', '1', 'c', '3')")) {
                parts.get(ClickHouseSql.class).execute(Sql.of("INSERT INTO " + table + " SELECT toUUID(?), 'm', " + tags
                        + ", toStartOfDay(now()) - toIntervalDay(number), minState(toFloat64(number)), maxState(toFloat64(number)),"
                        + " sumState(toFloat64(number)), countState() FROM numbers(" + DAYS + ") GROUP BY number", PROJECT));
            }
        }
        parts.get(ClickHouseSql.class).execute(Sql.of("INSERT INTO metric_histograms_1h (project_id, name, recorded_at, view, tags, cnt, total, min_val,"
                + " max_val, zero_cnt, buckets, weight_squares) SELECT toUUID(?), 'h', toStartOfHour(now()), '/', t, 2, 30, 10, 20, 1,"
                + " ([toInt32(5)], [2.]), w FROM (SELECT arrayJoin([(map('a', '1', 'b', '2'), 7.), (map('b', '2', 'a', '1'), 0.)]) AS p,"
                + " p.1 AS t, p.2 AS w)", PROJECT));
    }

    @AfterEach
    void drop() throws IOException {
        schema.close();
    }

    private void assertRepaired() {
        for (String table : List.of("metric_points_1h", "metric_points_1d")) {
            assertEquals(0, parts.get(ClickHouseSql.class).number(Sql.of("SELECT count() AS unsorted FROM " + table + " WHERE " + RollupTable.UNSORTED)));
            assertEquals(3 * DAYS, parts.get(ClickHouseSql.class).number(Sql.of("SELECT countMerge(count_val) AS points FROM " + table)), table);
            assertEquals(3 * DAYS * (DAYS - 1) / 2, parts.get(ClickHouseSql.class).number(Sql.of("SELECT toInt64(sumMerge(sum_val)) AS total FROM "
                    + table)), table);
            assertEquals(2 * DAYS, parts.get(ClickHouseSql.class).number(Sql.of("SELECT count() AS series FROM (SELECT 1 FROM " + table
                    + " GROUP BY recorded_at, tags)")), table);
        }
        assertEquals(0, parts.get(ClickHouseSql.class).number(Sql.of("SELECT count() AS left_over FROM system.tables WHERE database = currentDatabase()"
                + " AND (name LIKE '%_tagrepair_%' OR name LIKE '%_tagbuild')")));
    }

    @Test
    void mergesTheKeyOrdersOfASeriesWithoutLosingAPoint() {
        RollupRepair.Report report = new RollupRepair(parts.get(ClickHouseSql.class), _ -> { }).run();
        assertEquals(List.of(), report.skipped());
        assertEquals(4 * DAYS + 1, report.rowsBefore());
        assertRepaired();
        String merged = parts.get(ClickHouseSql.class).first(Sql.of("SELECT concat(toString(sum(cnt)), ' ', toString(sum(total)), ' ', toString(min(min_val)),"
                + " ' ', toString(max(max_val)), ' ', toString(sum(zero_cnt)), ' ', toString(sumMap(buckets.1, buckets.2)), ' ',"
                + " toString(sum(weight_squares)), ' ', toString(uniqExact(tags))) AS merged FROM metric_histograms_1h"),
                row -> row.text("merged"));
        assertEquals("4 60 10 20 2 ([5],[4]) 2007 1", merged);
        assertEquals(new RollupRepair.Report(0, 0, 0, List.of()), new RollupRepair(parts.get(ClickHouseSql.class), _ -> { }).run(), "nothing is left to do");
    }

    @ParameterizedTest
    @ValueSource(strings = {"stage", "publish", "move", "delete", "drop"})
    void aPassThatDiesBeforeAnyStepIsFinishedByTheNextOne(String step) {
        assertThrows(IllegalStateException.class, () -> new RollupRepair(parts.get(ClickHouseSql.class), reached -> {
            if (reached.equals(step)) {
                throw new IllegalStateException("lost the lock");
            }
        }).run());
        new RollupRepair(parts.get(ClickHouseSql.class), _ -> { }).run();
        assertRepaired();
    }
}
