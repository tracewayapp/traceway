package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.ResultRows;
import com.tracewayapp.traceway.query.logql.LogCount;
import com.tracewayapp.traceway.query.logql.LogField;
import com.tracewayapp.traceway.query.logql.LogFilter;
import com.tracewayapp.traceway.query.logql.LogLevel;
import com.tracewayapp.traceway.query.logql.LogLine;
import com.tracewayapp.traceway.query.logql.LogSelect;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.repositories.telemetry.LogStore;
import com.tracewayapp.traceway.repositories.telemetry.sql.ClickHouseRead;
import com.tracewayapp.traceway.repositories.telemetry.sql.SqlRead;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.springframework.stereotype.Repository;

/** Logs in ClickHouse, which keeps attributes as maps. */
@Repository
@ClickHouseStorage
public class ClickHouseLogStore implements LogStore {
    private static final long NANOS_PER_SECOND = 1_000_000_000L;

    private final ClickHouseRead clickHouseRead;

    ClickHouseLogStore(ClickHouseRead clickHouseRead) {
        this.clickHouseRead = clickHouseRead;
    }

    /** The key of an attribute is alphanumeric, so it is written into the query as it is. A missing key reads as ''. */
    private static String expression(LogField field) {
        return switch (field.kind()) {
            case SERVICE -> "service_name";
            case LEVEL -> "toUInt8(" + LogLevel.SQL + ")";
            case ATTRIBUTE -> {
                String key = "['" + field.key() + "']";
                yield "multiIf(resource_attributes" + key + " != '', resource_attributes" + key + ", log_attributes" + key
                    + " != '', log_attributes" + key + ", scope_attributes" + key + ")";
            }
        };
    }

    private static long nanos(Instant time) {
        return time.getEpochSecond() * NANOS_PER_SECOND + time.getNano();
    }

    private static LocalDate date(Instant time) {
        return time.atOffset(ZoneOffset.UTC).toLocalDate();
    }

    /** The table is partitioned by {@code timestamp_date}, so a range over it spares ClickHouse the other days. */
    private static void where(SqlRead read, LogFilter filter) {
        read.add(" FROM log_records WHERE project_id = ? AND timestamp > fromUnixTimestamp64Nano(?)"
                + " AND timestamp <= fromUnixTimestamp64Nano(?) AND timestamp_date >= ? AND timestamp_date <= ?",
            filter.projectId(), nanos(filter.after()), nanos(filter.until()), date(filter.after()).minusDays(1).toString(),
            date(filter.until()).plusDays(1).toString());
        filter.where(read, ClickHouseLogStore::expression, "position(body, ?)");
    }

    @Override
    public void stream(LogSelect select, Interruption interruption, Predicate<LogLine> reader) {
        SqlRead read = new SqlRead().add("SELECT timestamp, trace_id, span_id, severity_text, severity_number, service_name, body,"
            + " resource_attributes, scope_name, scope_attributes, log_attributes");
        where(read, select.filter());
        read.add(switch (select.order()) {
            case OLDEST_FIRST -> " ORDER BY timestamp, id";
            case NEWEST_FIRST -> " ORDER BY timestamp DESC, id DESC";
            case NONE -> "";
        });
        if (select.limit() > 0) {
            read.add(" LIMIT " + select.limit());
        }
        clickHouseRead.run(read, interruption, row -> reader.test(line(row)));
    }

    private static LogLine line(ResultRows row) {
        return new LogLine(nanos(row.time("timestamp")), row.text("trace_id"), row.text("span_id"), row.text("severity_text"),
            row.integer("severity_number"), row.text("service_name"), row.text("body"), attributes(row, "resource_attributes"),
            row.text("scope_name"), attributes(row, "scope_attributes"), attributes(row, "log_attributes"));
    }

    private static Map<String, String> attributes(ResultRows row, String column) {
        Map<String, String> attributes = row.map(column);
        return attributes == null ? Map.of() : attributes;
    }

    @Override
    public List<LogCount.Row> count(LogCount count, Interruption interruption) {
        SqlRead read = new SqlRead().add("intDiv(toUnixTimestamp64Nano(timestamp) - ? + ? - 1, ?) AS bucket,"
            + " length(body) AS line_bytes", count.origin(), count.width(), count.width());
        StringBuilder keys = new StringBuilder("bucket");
        for (int i = 0; i < count.groupBy().size(); i++) {
            LogField field = count.groupBy().get(i);
            String value = "toString(" + expression(field) + ")";
            // One byte past the limit marks a value that was cut.
            read.add(", " + (field.kind() == LogField.Kind.LEVEL ? value
                : "substr(" + value + ", 1, " + (LogCount.MAX_LABEL_BYTES + 1) + ")") + " AS g" + i);
            keys.append(", g").append(i);
        }
        where(read, count.filter());
        read.add(" LIMIT " + count.maxLines());
        List<LogCount.Row> rows = new ArrayList<>();
        long[] left = {count.maxGroupBytes()};
        clickHouseRead.run(new SqlRead().add("SELECT " + keys + ", count() AS lines, sum(line_bytes) AS size FROM (SELECT ")
                .add(read)
            .add(") AS matched GROUP BY " + keys + " LIMIT " + count.maxRows()), interruption, row -> {
                List<String> values = new ArrayList<>();
                for (int i = 0; i < count.groupBy().size(); i++) {
                    byte[] value = row.bytes("g" + i);
                    left[0] -= value.length + 16;
                    if (value.length > LogCount.MAX_LABEL_BYTES || left[0] < 0) {
                        throw new LogCount.TooWideException();
                    }
                    values.add(new String(value, StandardCharsets.UTF_8));
                }
                return rows.add(new LogCount.Row(row.number("bucket"), values, row.number("lines"), row.number("size")));
            });
        return rows;
    }
}
