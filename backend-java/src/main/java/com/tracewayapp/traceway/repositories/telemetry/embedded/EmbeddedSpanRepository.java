package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import com.tracewayapp.traceway.repositories.telemetry.DroppedRows;
import com.tracewayapp.traceway.repositories.telemetry.IngestCounters;
import com.tracewayapp.traceway.repositories.telemetry.SpanInsert;
import com.tracewayapp.traceway.repositories.telemetry.SpanOwner;
import com.tracewayapp.traceway.repositories.telemetry.SpanRepository;
import com.tracewayapp.traceway.repositories.telemetry.SpanRow;
import com.tracewayapp.traceway.repositories.telemetry.SpanTimes;
import com.tracewayapp.traceway.repositories.telemetry.SpanWrite;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
class EmbeddedSpanRepository implements SpanRepository {
    private static final TableRows<SpanRow> SPANS = new TableRows<>("spans_v2", """
            project_id, trace_id, span_id, parent_span_id, name, span_kind, status_code, status_message, service_name, \
            scope_name, scope_version, start_time_unix_nano, end_time_unix_nano, duration, recorded_at, trace_state, flags, \
            dropped_attributes_count, dropped_events_count, dropped_links_count, resource_schema_url, scope_schema_url, \
            span_attributes, resource, scope, events, links, otlp""", EmbeddedSpanRepository::values);

    private static final TableRows<SpanRow> WITH_TRACE_KEY = SPANS.with("trace_key",
            row -> DuckDbDialect.traceKey(row.span().projectId(), row.span().traceId()));

    private final RowWriter writer;
    private final TableRows<SpanRow> table;
    /** Told about every span that is left out before the write. */
    private final Consumer<SpanRow.InvalidSpanException> refused;

    EmbeddedSpanRepository(Db db, RowWriter writer) {
        this.writer = writer;
        boolean duckDb = db.storage() == Storage.DUCKDB;
        this.table = duckDb ? WITH_TRACE_KEY : SPANS;
        this.refused = duckDb ? reason -> DroppedRows.report(table.table(), reason) : IngestCounters::spanRejected;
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
            AttributeText.json(row.attributes()), context.resourceJson(), context.scopeJson(), row.eventsJson(), row.linksJson(),
            row.payload(),
        };
    }
}
