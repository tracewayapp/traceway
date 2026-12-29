package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.db.clickhouse.NativeBlock;
import com.tracewayapp.traceway.repositories.telemetry.MetricPointRows;
import java.util.UUID;

/** Writes the points of metrics into the columns of a block. */
final class NativeMetricPointRows extends NativeRows<NativeMetricPointRows.Columns> implements MetricPointRows {
    private static final long NANOS_PER_MILLISECOND = 1_000_000;

    private final UUID projectId;

    NativeMetricPointRows(BlockPool<Columns> pool, Columns columns, UUID projectId) {
        super(pool, columns);
        this.projectId = projectId;
    }

    /** The columns of {@link ClickHouseMetricPointRepository#INSERT}. */
    static final class Columns extends BlockPool.Columns {
        private final NativeBlock.Ids projectIds;
        private final NativeBlock.RepeatedTexts names;
        private final NativeBlock.Numbers values;
        private final NativeBlock.TextMaps tags;
        private final NativeBlock.Numbers recordedAt;

        Columns(NativeBlock block) throws NativeBlock.OtherTypeException {
            super(block);
            projectIds = block.ids();
            names = block.repeatedTexts();
            values = block.numbers("Float64", 8);
            tags = block.textMaps();
            recordedAt = block.numbers("DateTime64(3)", 8);
        }
    }

    @Override
    void writeShared(int rows) {}

    @Override
    void writeCommon(int rows) {
        columns().projectIds.add(projectId, rows);
    }

    @Override
    public void add(Row row) {
        Columns to = columns();
        to.block().inPartition(row.time);
        to.names.add(row.name);
        to.values.add(Double.doubleToRawLongBits(row.value));
        to.tags.add(row.tags);
        // A time that an int64 cannot hold wraps, as it does for a point that is an object.
        to.recordedAt.add(row.time / NANOS_PER_MILLISECOND);
        counted();
    }
}
