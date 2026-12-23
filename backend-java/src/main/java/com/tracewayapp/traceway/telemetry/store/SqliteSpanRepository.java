package com.tracewayapp.traceway.telemetry.store;

import java.util.ArrayList;
import java.util.List;

public final class SqliteSpanRepository implements SpanRepository {
    private static final String COLUMNS = """
            project_id, trace_id, span_id, parent_span_id, name, span_kind, status_code, status_message, service_name, \
            scope_name, scope_version, start_time_unix_nano, end_time_unix_nano, duration, recorded_at, trace_state, flags, \
            dropped_attributes_count, dropped_events_count, dropped_links_count, resource_schema_url, scope_schema_url, \
            span_attributes, resource, scope, events, links, otlp""";

    @Override
    public SpanInsert prepareInsert(List<SpanWrite> spans) {
        List<SpanOwner> rejected = new ArrayList<>();
        List<Object[]> rows = new ArrayList<>(spans.size());
        for (SpanWrite span : spans) {
            try {
                rows.add(values(SpanRow.of(span)));
            } catch (SpanRow.InvalidSpanException e) {
                IngestCounters.spanRejected(e);
                rejected.add(new SpanOwner(span.projectId(), span.traceId(), span.spanId()));
            }
        }
        return new SpanInsert(rejected, () -> {
            SqliteInserts.insert("spans_v2", COLUMNS, rows, row -> row);
            return List.of();
        });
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
            SqliteInserts.json(row.attributes()), context.resourceJson(), context.scopeJson(), row.eventsJson(), row.linksJson(),
            row.payload(),
        };
    }
}
