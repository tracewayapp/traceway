package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RollupTableTest {
    @ParameterizedTest
    @ValueSource(strings = {"202609", "2026_09", "all"})
    void theNameOfAStagingTableCarriesThePartitionAndTheFirstDay(String partition) {
        RollupTable.Staged staged = RollupTable.POINTS_HOURLY.staged(partition, LocalDate.of(2026, 9, 3));
        assertEquals("metric_points_1h_tagrepair_" + partition + "_20260903", staged.name());
        assertEquals(staged, RollupTable.POINTS_HOURLY.staged(staged.name()));
    }

    /** Without a first day nothing bounds the delete, so the pass must stop. */
    @ParameterizedTest
    @ValueSource(strings = {"metric_points_1h_tagrepair_202609", "metric_points_1h_tagrepair_202609_20261340",
            "metric_points_1h_tagrepair__20260903"})
    void refusesANameWithoutAFirstDay(String name) {
        assertThrows(IllegalStateException.class, () -> RollupTable.POINTS_HOURLY.staged(name));
    }

    @Test
    void mergesAHistogramRowFromBeforeWeightsWereKept() {
        String merge = RollupTable.HISTOGRAMS_DAILY.merge();
        assertTrue(merge.contains("sum(if(weight_squares > 0, weight_squares, cnt * 1000))"), merge);
        assertTrue(merge.endsWith("GROUP BY project_id, name, recorded_at, release, env, os, os_major, client, client_major,"
                + " form_factor, device_class, network, country, view, sorted_tags"), merge);
    }
}
