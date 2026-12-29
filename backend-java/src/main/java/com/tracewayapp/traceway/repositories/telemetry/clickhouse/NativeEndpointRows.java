package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.db.clickhouse.NativeBlock;
import com.tracewayapp.traceway.repositories.telemetry.EndpointRows;
import com.tracewayapp.traceway.repositories.telemetry.SpanRows;
import java.util.UUID;

/** Writes requests into the columns of a block. */
final class NativeEndpointRows extends NativeRows<NativeEndpointRows.Columns> implements EndpointRows {
    private static final long NANOS_PER_MICROSECOND = 1000;

    private final UUID projectId;
    private String appVersion;
    private String serverName;

    NativeEndpointRows(BlockPool<Columns> pool, Columns columns, UUID projectId) {
        super(pool, columns);
        this.projectId = projectId;
    }

    /** The columns of {@link ClickHouseEndpointRepository#INSERT}. */
    static final class Columns extends BlockPool.Columns {
        private final NativeBlock.Ids ids;
        private final NativeBlock.Ids projectIds;
        private final NativeBlock.RepeatedTexts endpoints;
        private final NativeBlock.Numbers durations;
        private final NativeBlock.Numbers recordedAt;
        private final NativeBlock.Numbers statusCodes;
        private final NativeBlock.Numbers bodySizes;
        private final NativeBlock.Texts clientIps;
        private final NativeBlock.Texts attributes;
        private final NativeBlock.RepeatedTexts appVersions;
        private final NativeBlock.RepeatedTexts serverNames;
        private final NativeBlock.Texts traceIds;
        private final NativeBlock.Texts spanIds;
        private final NativeBlock.Texts parentSpanIds;
        private final NativeBlock.Numbers isStream;
        private final NativeBlock.Numbers isRoot;

        Columns(NativeBlock block) throws NativeBlock.OtherTypeException {
            super(block);
            ids = block.ids();
            projectIds = block.ids();
            endpoints = block.repeatedTexts();
            durations = block.numbers("Int64", 8);
            recordedAt = block.numbers("DateTime64(6)", 8);
            statusCodes = block.numbers("Int16", 2);
            bodySizes = block.numbers("Int32", 4);
            clientIps = block.texts();
            attributes = block.texts();
            appVersions = block.repeatedTexts();
            serverNames = block.repeatedTexts();
            traceIds = block.texts();
            spanIds = block.texts();
            parentSpanIds = block.texts();
            isStream = block.numbers("UInt8", 1);
            isRoot = block.numbers("UInt8", 1);
        }
    }

    @Override
    public void in(String nextAppVersion, String nextServerName) {
        endGroup();
        appVersion = nextAppVersion;
        serverName = nextServerName;
    }

    @Override
    void writeShared(int rows) {
        columns().appVersions.add(appVersion, rows);
        columns().serverNames.add(serverName, rows);
    }

    @Override
    void writeCommon(int rows) {
        columns().projectIds.add(projectId, rows);
    }

    @Override
    public void add(Row row, SpanRows.Row span) {
        Columns to = columns();
        to.block().inPartition(span.start);
        to.ids.add(row.id);
        to.endpoints.add(row.endpoint);
        to.durations.add(span.duration());
        to.recordedAt.add(Long.divideUnsigned(span.start, NANOS_PER_MICROSECOND));
        to.statusCodes.add(row.statusCode);
        to.bodySizes.add(row.bodySize);
        to.clientIps.add(row.clientIp);
        to.attributes.addJson(span.attributes);
        to.traceIds.addHex(span.traceId);
        to.spanIds.addHex(span.spanId);
        to.parentSpanIds.addHex(span.parentSpanId);
        to.isStream.add(row.isStream ? 1 : 0);
        to.isRoot.add(span.parentSpanId.length() == 0 ? 1 : 0);
        counted();
    }
}
