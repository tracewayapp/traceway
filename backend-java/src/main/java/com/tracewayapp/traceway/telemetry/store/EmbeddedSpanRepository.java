package com.tracewayapp.traceway.telemetry.store;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** spans_v2 in the embedded stores. */
final class EmbeddedSpanRepository implements SpanRepository {
    static final TableRows<SpanRow> SPANS = new TableRows<>("spans_v2", """
            project_id, trace_id, span_id, parent_span_id, name, span_kind, status_code, status_message, service_name, \
            scope_name, scope_version, start_time_unix_nano, end_time_unix_nano, duration, recorded_at, trace_state, flags, \
            dropped_attributes_count, dropped_events_count, dropped_links_count, resource_schema_url, scope_schema_url, \
            span_attributes, resource, scope, events, links, otlp""", EmbeddedSpanRepository::values);

    private final TableRows<SpanRow> table;
    private final RowWriter writer;
    private final Consumer<SpanRow.InvalidSpanException> refused;

    /** @param refused told about every span that is left out before the write */
    EmbeddedSpanRepository(TableRows<SpanRow> table, RowWriter writer, Consumer<SpanRow.InvalidSpanException> refused) {
        this.table = table;
        this.writer = writer;
        this.refused = refused;
    }

    @Override
    public SpanInsert prepareInsert(List<SpanWrite> spans) {
        List<SpanOwner> rejected = new ArrayList<>();
        List<SpanRow> rows = new ArrayList<>(spans.size());
        for (SpanWrite span : spans) {
            try {
                rows.add(SpanRow.of(span));
            } catch (SpanRow.InvalidSpanException e) {
                refused.accept(e);
                rejected.add(owner(span));
            }
        }
        return new SpanInsert(rejected, () -> writer.write(table, rows).stream().map(row -> owner(row.span())).toList());
    }

    private static SpanOwner owner(SpanWrite span) {
        return new SpanOwner(span.projectId(), span.traceId(), span.spanId());
    }

    private static Object[] values(SpanRow row) {
        var span = row.span();
        var source = row.source();
        var context = row.context();
        if (!SpanTimes.isStorable(source.getStartTimeUnixNano())) {
            IngestCounters.spanTimeFallback();
        }
        return new Object[] {
            span.projectId(), span.traceId(), span.spanId(), span.parentSpanId(), span.name(), span.spanKind(),
            span.statusCode(), source.getStatus().getMessage(), span.serviceName(), span.scopeName(), context.scopeVersion(),
            Long.toUnsignedString(source.getStartTimeUnixNano()), Long.toUnsignedString(source.getEndTimeUnixNano()),
            span.duration(), row.recordedAt(), source.getTraceState(), Integer.toUnsignedLong(source.getFlags()),
            Integer.toUnsignedLong(source.getDroppedAttributesCount()), Integer.toUnsignedLong(source.getDroppedEventsCount()),
            Integer.toUnsignedLong(source.getDroppedLinksCount()), context.resourceSchemaUrl(), context.scopeSchemaUrl(),
            EmbeddedTables.json(row.attributes()), context.resourceJson(), context.scopeJson(), row.eventsJson(), row.linksJson(),
            row.payload(),
        };
    }
}
