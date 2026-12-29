package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.db.clickhouse.NativeBlock;
import com.tracewayapp.traceway.db.clickhouse.TestTypes;
import com.tracewayapp.traceway.models.telemetry.MetricPoint;
import com.tracewayapp.traceway.repositories.telemetry.MetricPointRows;
import com.tracewayapp.traceway.repositories.telemetry.SpanTimes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/** Points written into columns make the same block as those that are objects. */
class NativeMetricPointRowsTest {
    private static final UUID PROJECT = UUID.randomUUID();
    private static final Map<String, String> TYPES = Map.of("project_id", "UUID", "name", "LowCardinality(String)",
            "value", "Float64", "tags", "Map(LowCardinality(String), String)", "recorded_at", "DateTime64(3)");

    @Test
    void makesTheSameBlocks() throws Exception {
        Random random = new Random(1);
        RandomTexts texts = new RandomTexts(random);
        NativeMetricPointRows.Columns columns =
                new NativeMetricPointRows.Columns(new NativeBlock(ClickHouseMetricPointRepository.INSERT, TestTypes.of(TYPES)));
        for (int i = 0; i < 500; i++) {
            columns.block().clear();
            NativeMetricPointRows rows = new NativeMetricPointRows(null, columns, PROJECT);
            MetricPointRows.Row row = new MetricPointRows.Row();
            List<MetricPoint> points = new ArrayList<>();
            for (int j = random.nextInt(60); j >= 0; j--) {
                Map<String, String> tags = texts.map(10);
                row.name.set(texts.text(10));
                row.value = random.nextGaussian();
                row.time = j < 50 ? 1_790_000_000_000_000_000L + random.nextInt() : random.nextLong();
                texts.fill(row.tags, tags == null ? Map.of() : tags);
                rows.add(row);
                points.add(new MetricPoint(PROJECT, row.name.toString(), row.value, tags, SpanTimes.toInstant(row.time)));
            }
            assertArrayEquals(ClickHouseMetricPointRepository.INSERT.encode(TestTypes.of(TYPES), points,
                    ClickHouseMetricPointRepository::values).bytes(), rows.toInsertBlock().bytes());
        }
    }
}
