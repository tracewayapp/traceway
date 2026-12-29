package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.db.clickhouse.NativeBlock;
import com.tracewayapp.traceway.repositories.telemetry.SpanContext;
import com.tracewayapp.traceway.repositories.telemetry.SpanRows;
import java.util.UUID;

/** Writes spans into the columns of a block. */
final class NativeSpanRows extends NativeRows<NativeSpanRows.Columns> implements SpanRows {
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final String NONE = "[]";

    private final UUID projectId;
    private SpanContext context;
    private String serviceName;

    NativeSpanRows(BlockPool<Columns> pool, Columns columns, UUID projectId) {
        super(pool, columns);
        this.projectId = projectId;
    }

    /** The columns of {@link ClickHouseSpanRepository#INSERT}. */
    static final class Columns extends BlockPool.Columns {
        private final NativeBlock.Ids projectIds;
        private final NativeBlock.Texts traceIds;
        private final NativeBlock.Texts spanIds;
        private final NativeBlock.Texts parentSpanIds;
        private final NativeBlock.Texts names;
        private final NativeBlock.Numbers kinds;
        private final NativeBlock.Numbers statusCodes;
        private final NativeBlock.Texts statusMessages;
        private final NativeBlock.RepeatedTexts serviceNames;
        private final NativeBlock.RepeatedTexts scopeNames;
        private final NativeBlock.RepeatedTexts scopeVersions;
        private final NativeBlock.Numbers starts;
        private final NativeBlock.Numbers ends;
        private final NativeBlock.Numbers durations;
        private final NativeBlock.Numbers recordedAt;
        private final NativeBlock.Texts traceStates;
        private final NativeBlock.Numbers flags;
        private final NativeBlock.Numbers droppedAttributes;
        private final NativeBlock.Numbers droppedEvents;
        private final NativeBlock.Numbers droppedLinks;
        private final NativeBlock.RepeatedTexts resourceSchemaUrls;
        private final NativeBlock.RepeatedTexts scopeSchemaUrls;
        private final NativeBlock.TextMaps attributes;
        private final NativeBlock.RepeatedTexts resources;
        private final NativeBlock.RepeatedTexts scopes;
        private final NativeBlock.Texts events;
        private final NativeBlock.Texts links;
        private final NativeBlock.RepeatedTexts resourceEnvelopes;
        private final NativeBlock.RepeatedTexts scopeEnvelopes;
        private final NativeBlock.Texts payloads;

        Columns(NativeBlock block) throws NativeBlock.OtherTypeException {
            super(block);
            projectIds = block.ids();
            traceIds = block.texts();
            spanIds = block.texts();
            parentSpanIds = block.texts();
            names = block.texts();
            kinds = block.numbers("Int32", 4);
            statusCodes = block.numbers("Int32", 4);
            statusMessages = block.texts();
            serviceNames = block.repeatedTexts();
            scopeNames = block.repeatedTexts();
            scopeVersions = block.repeatedTexts();
            starts = block.numbers("UInt64", 8);
            ends = block.numbers("UInt64", 8);
            durations = block.numbers("Int64", 8);
            recordedAt = block.numbers("DateTime", 4);
            traceStates = block.texts();
            flags = block.numbers("UInt32", 4);
            droppedAttributes = block.numbers("UInt32", 4);
            droppedEvents = block.numbers("UInt32", 4);
            droppedLinks = block.numbers("UInt32", 4);
            resourceSchemaUrls = block.repeatedTexts();
            scopeSchemaUrls = block.repeatedTexts();
            attributes = block.textMaps();
            resources = block.repeatedTexts();
            scopes = block.repeatedTexts();
            events = block.texts();
            links = block.texts();
            resourceEnvelopes = block.repeatedTexts();
            scopeEnvelopes = block.repeatedTexts();
            payloads = block.texts();
        }
    }

    @Override
    public void in(SpanContext nextContext, String nextServiceName) {
        endGroup();
        context = nextContext;
        serviceName = nextServiceName;
    }

    @Override
    void writeShared(int rows) {
        Columns to = columns();
        to.serviceNames.add(serviceName, rows);
        to.scopeNames.add(context.scopeName(), rows);
        to.scopeVersions.add(context.scopeVersion(), rows);
        to.resourceSchemaUrls.add(context.resourceSchemaUrl(), rows);
        to.scopeSchemaUrls.add(context.scopeSchemaUrl(), rows);
        to.resources.add(context.resourceJson(), rows);
        to.scopes.add(context.scopeJson(), rows);
        to.resourceEnvelopes.add(context.resourceEnvelope(), rows);
        to.scopeEnvelopes.add(context.scopeEnvelope(), rows);
    }

    @Override
    void writeCommon(int rows) {
        Columns to = columns();
        to.projectIds.add(projectId, rows);
        to.events.add(NONE, rows);
        to.links.add(NONE, rows);
    }

    @Override
    public void add(Row row) {
        Columns to = columns();
        to.block().inPartition(row.start);
        to.traceIds.addHex(row.traceId);
        to.spanIds.addHex(row.spanId);
        to.parentSpanIds.addHex(row.parentSpanId);
        to.names.add(row.name);
        to.kinds.add(row.kind);
        to.statusCodes.add(row.statusCode);
        to.statusMessages.add(row.statusMessage);
        to.starts.add(row.start);
        to.ends.add(row.end);
        to.durations.add(row.duration());
        to.recordedAt.add(Long.divideUnsigned(row.start, NANOS_PER_SECOND));
        to.traceStates.add(row.traceState);
        to.flags.add(row.flags);
        to.droppedAttributes.add(row.droppedAttributes);
        to.droppedEvents.add(row.droppedEvents);
        to.droppedLinks.add(row.droppedLinks);
        to.attributes.add(row.attributes);
        to.payloads.add(row.payload);
        counted();
    }
}
