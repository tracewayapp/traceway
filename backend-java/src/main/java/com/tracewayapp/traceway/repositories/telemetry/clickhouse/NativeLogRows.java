package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.db.clickhouse.NativeBlock;
import com.tracewayapp.traceway.repositories.telemetry.LogRows;
import java.util.UUID;
import java.util.function.Supplier;

/** Writes log records into the columns of a block. */
final class NativeLogRows extends NativeRows<NativeLogRows.Columns> implements LogRows {
    private final UUID projectId;
    private final Supplier<UUID> ids;
    private Scope scope;

    NativeLogRows(BlockPool<Columns> pool, Columns columns, UUID projectId, Supplier<UUID> ids) {
        super(pool, columns);
        this.projectId = projectId;
        this.ids = ids;
    }

    /** The columns of {@link ClickHouseLogRecordRepository#INSERT}. */
    static final class Columns extends BlockPool.Columns {
        private final NativeBlock.Ids ids;
        private final NativeBlock.Ids projectIds;
        private final NativeBlock.Numbers timestamps;
        private final NativeBlock.Texts traceIds;
        private final NativeBlock.Texts spanIds;
        private final NativeBlock.Numbers traceFlags;
        private final NativeBlock.RepeatedTexts severityTexts;
        private final NativeBlock.Numbers severityNumbers;
        private final NativeBlock.RepeatedTexts serviceNames;
        private final NativeBlock.Texts bodies;
        private final NativeBlock.RepeatedTexts resourceSchemaUrls;
        private final NativeBlock.TextMaps resourceAttributes;
        private final NativeBlock.RepeatedTexts scopeSchemaUrls;
        private final NativeBlock.Texts scopeNames;
        private final NativeBlock.RepeatedTexts scopeVersions;
        private final NativeBlock.TextMaps scopeAttributes;
        private final NativeBlock.TextMaps logAttributes;

        Columns(NativeBlock block) throws NativeBlock.OtherTypeException {
            super(block);
            ids = block.ids();
            projectIds = block.ids();
            timestamps = block.numbers("DateTime64(9)", 8);
            traceIds = block.texts();
            spanIds = block.texts();
            traceFlags = block.numbers("UInt8", 1);
            severityTexts = block.repeatedTexts();
            severityNumbers = block.numbers("UInt8", 1);
            serviceNames = block.repeatedTexts();
            bodies = block.texts();
            resourceSchemaUrls = block.repeatedTexts();
            resourceAttributes = block.textMaps();
            scopeSchemaUrls = block.repeatedTexts();
            scopeNames = block.texts();
            scopeVersions = block.repeatedTexts();
            scopeAttributes = block.textMaps();
            logAttributes = block.textMaps();
        }
    }

    @Override
    public void in(Scope next) {
        endGroup();
        scope = next;
    }

    @Override
    void writeShared(int rows) {
        Columns to = columns();
        to.serviceNames.add(scope.serviceName(), rows);
        to.resourceSchemaUrls.add(scope.resourceSchemaUrl(), rows);
        to.resourceAttributes.add(scope.resourceAttributes(), rows);
        to.scopeSchemaUrls.add(scope.scopeSchemaUrl(), rows);
        to.scopeNames.add(scope.scopeName(), rows);
        to.scopeVersions.add(scope.scopeVersion(), rows);
        to.scopeAttributes.add(scope.scopeAttributes(), rows);
    }

    @Override
    void writeCommon(int rows) {
        columns().projectIds.add(projectId, rows);
    }

    @Override
    public void add(Row row) {
        Columns to = columns();
        to.block().inPartition(row.time);
        to.ids.add(ids.get());
        to.timestamps.add(row.time);
        to.traceIds.addHex(row.traceId);
        to.spanIds.addHex(row.spanId);
        to.traceFlags.add(row.traceFlags);
        to.severityTexts.add(row.severityText);
        to.severityNumbers.add(row.severityNumber);
        to.bodies.add(row.body);
        to.logAttributes.add(row.attributes);
        counted();
    }
}
