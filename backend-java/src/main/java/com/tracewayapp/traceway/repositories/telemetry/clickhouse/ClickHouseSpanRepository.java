package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Partition;
import com.tracewayapp.traceway.repositories.telemetry.IngestCounters;
import com.tracewayapp.traceway.repositories.telemetry.SpanInsert;
import com.tracewayapp.traceway.repositories.telemetry.SpanOwner;
import com.tracewayapp.traceway.repositories.telemetry.SpanRepository;
import com.tracewayapp.traceway.repositories.telemetry.SpanRow;
import com.tracewayapp.traceway.repositories.telemetry.SpanRows;
import com.tracewayapp.traceway.repositories.telemetry.SpanTimes;
import com.tracewayapp.traceway.repositories.telemetry.SpanWrite;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Repository;

/** spans_v2. The OTLP payload is kept in three parts, because all spans of a group share two of them. */
@Repository
@ClickHouseStorage
public class ClickHouseSpanRepository implements SpanRepository {
    static final InsertStatement INSERT = InsertStatement.of("spans_v2", """
            project_id, trace_id, span_id, parent_span_id, name, span_kind, status_code, status_message, service_name, \
            scope_name, scope_version, start_time_unix_nano, end_time_unix_nano, duration, recorded_at, trace_state, flags, \
            dropped_attributes_count, dropped_events_count, dropped_links_count, resource_schema_url, scope_schema_url, \
            span_attributes, resource, scope, events, links, resource_pb, scope_pb, span_pb""", Partition.daily("recorded_at"));
    private static final long SECONDS_PER_DAY = 86_400;
    /** How many inserts one request may cause when its spans are spread over more partitions than one insert may touch. */
    static final int MAX_INSERTS = 8;

    private final ClickHouseInserts clickHouseInserts;
    private final BlockPool<NativeSpanRows.Columns> blocks;

    ClickHouseSpanRepository(ClickHouseInserts clickHouseInserts) {
        this.clickHouseInserts = clickHouseInserts;
        this.blocks = new BlockPool<>(INSERT, clickHouseInserts, NativeSpanRows.Columns::new);
    }

    @Override
    public @Nullable SpanRows newRows(UUID projectId) {
        NativeSpanRows.Columns columns = blocks.take();
        return columns == null ? null : new NativeSpanRows(blocks, columns, projectId);
    }

    /** The spans of a request in inserts that each stay within the partition limit, and the ones that are too many. */
    record Batches(List<List<SpanRow>> inserts, List<SpanRow> overflow) {
        static Batches of(List<SpanRow> rows) {
            if (rows.stream().mapToLong(ClickHouseSpanRepository::day).distinct().count() <= Partition.MAX_PER_INSERT) {
                return new Batches(List.of(rows), List.of());
            }
            List<SpanRow> byDay = rows.stream().sorted(Comparator.comparingLong(ClickHouseSpanRepository::day)).toList();
            List<List<SpanRow>> inserts = new ArrayList<>();
            int start = 0;
            int days = 0;
            for (int i = 0; i < byDay.size(); i++) {
                if (i > 0 && day(byDay.get(i)) == day(byDay.get(i - 1))) {
                    continue;
                }
                if (days == Partition.MAX_PER_INSERT) {
                    inserts.add(byDay.subList(start, i));
                    start = i;
                    days = 0;
                    if (inserts.size() == MAX_INSERTS) {
                        return new Batches(inserts, byDay.subList(i, byDay.size()));
                    }
                }
                days++;
            }
            inserts.add(byDay.subList(start, byDay.size()));
            return new Batches(inserts, List.of());
        }
    }

    private static long day(SpanRow row) {
        Instant time = row.recordedAt();
        return time.getEpochSecond() / SECONDS_PER_DAY;
    }

    @Override
    public SpanInsert prepareInsert(List<SpanWrite> spans) {
        List<SpanOwner> rejected = new ArrayList<>();
        List<SpanRow> rows = new ArrayList<>(spans.size());
        for (SpanWrite span : spans) {
            try {
                SpanRow row = SpanRow.of(span);
                if (!SpanTimes.isStorable(row.source().getStartTimeUnixNano())) {
                    IngestCounters.spanTimeFallback();
                }
                rows.add(row);
            } catch (SpanRow.InvalidSpanException e) {
                reject(span, e, rejected);
            }
        }
        if (rows.isEmpty()) {
            return new SpanInsert(rejected, List::of);
        }
        Batches batches = Batches.of(rows);
        for (SpanRow row : batches.overflow()) {
            reject(row.span(), new SpanRow.InvalidSpanException("one request spans more than "
                    + Partition.MAX_PER_INSERT * MAX_INSERTS + " daily partitions"), rejected);
        }
        return new SpanInsert(rejected, () -> {
            batches.inserts().forEach(insert -> clickHouseInserts.insert(INSERT, insert, ClickHouseSpanRepository::values));
            return List.of();
        });
    }

    private static void reject(SpanWrite span, SpanRow.InvalidSpanException reason, List<SpanOwner> rejected) {
        IngestCounters.spanRejected(reason);
        rejected.add(new SpanOwner(span.projectId(), span.traceId(), span.spanId()));
    }

    static Object[] values(SpanRow row) {
        var span = row.span();
        var source = row.source();
        var context = row.context();
        return new Object[] {
            span.projectId(), span.traceId(), span.spanId(), span.parentSpanId(), span.name(), span.spanKind(),
            span.statusCode(), source.getStatus().getMessage(), span.serviceName(), span.scopeName(), context.scopeVersion(),
            source.getStartTimeUnixNano(), source.getEndTimeUnixNano(), span.duration(), row.recordedAt(),
            source.getTraceState(), source.getFlags(), source.getDroppedAttributesCount(), source.getDroppedEventsCount(),
            source.getDroppedLinksCount(), context.resourceSchemaUrl(), context.scopeSchemaUrl(), row.attributes(),
            context.resourceJson(), context.scopeJson(), row.eventsJson(), row.linksJson(), context.resourceEnvelope(),
            context.scopeEnvelope(), source.toByteArray(),
        };
    }
}
