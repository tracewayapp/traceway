package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.query.logql.LogCount;
import com.tracewayapp.traceway.query.logql.LogField;
import com.tracewayapp.traceway.query.logql.LogFilter;
import com.tracewayapp.traceway.query.logql.LogLevel;
import com.tracewayapp.traceway.query.logql.LogLine;
import com.tracewayapp.traceway.query.logql.LogSelect;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.query.text.ByteText;
import com.tracewayapp.traceway.repositories.telemetry.LogStore;
import com.tracewayapp.traceway.repositories.telemetry.sql.SqlRead;
import com.tracewayapp.traceway.repositories.telemetry.sql.StoreException;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;

/** Logs of an embedded telemetry store, which keeps attributes as JSON. */
abstract sealed class EmbeddedLogStore implements LogStore permits SqliteLogStore, DuckDbLogStore {
    private static final TypeReference<Map<String, String>> ATTRIBUTES = new TypeReference<>() {};

    private final Database database;

    EmbeddedLogStore(Database database) {
        this.database = database;
    }

    /** The first column of a row, {@link #time}, in Unix nanoseconds. */
    abstract long nanos(ResultSet row) throws SQLException;

    /** {@code timestamp} in the form {@link #nanos} reads. */
    abstract String time();

    /** The bucket of a count a line falls in; its parameters are the origin and twice the width, in nanoseconds. */
    abstract String bucket();

    /** The length of {@code body} in UTF-8. */
    abstract String bodyBytes();

    /** The text at a path of a JSON column. */
    abstract String text(String column, String path);

    /** The first bytes or characters of a value, one more than a label may have in bytes, which marks one that was cut. */
    abstract String label(String value);

    /** The key of an attribute is alphanumeric, so it is written into the JSON path as it is. */
    private String expression(LogField field) {
        return switch (field.kind()) {
            case SERVICE -> "service_name";
            case LEVEL -> "(" + LogLevel.SQL + ")";
            case ATTRIBUTE -> {
                String path = "'$.\"" + field.key() + "\"'";
                yield "COALESCE(NULLIF(" + text("resource_attributes", path) + ", ''), NULLIF(" + text("log_attributes", path)
                    + ", ''), NULLIF(" + text("scope_attributes", path) + ", ''), '')";
            }
        };
    }

    private void where(SqlRead read, LogFilter filter) {
        read.add(" FROM log_records WHERE project_id = ? AND timestamp > ? AND timestamp <= ?",
            filter.projectId().toString(), filter.after(), filter.until());
        filter.where(read, this::expression, "INSTR(body, ?)");
    }

    @Override
    public void stream(LogSelect select, Interruption interruption, Predicate<LogLine> reader) {
        SqlRead read = new SqlRead().add("SELECT " + time() + ", trace_id, span_id, severity_text, severity_number, service_name, body,"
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
        read.run(database, interruption, row -> reader.test(line(row)));
    }

    private LogLine line(ResultSet row) throws SQLException {
        return new LogLine(nanos(row), textAt(row, 2), textAt(row, 3), textAt(row, 4), row.getInt(5),
            textAt(row, 6), textAt(row, 7), attributes(row, 8), textAt(row, 9), attributes(row, 10), attributes(row, 11));
    }

    private static String textAt(ResultSet row, int column) throws SQLException {
        String text = row.getString(column);
        return text == null ? "" : text;
    }

    private static Map<String, String> attributes(ResultSet row, int column) throws SQLException {
        String json = row.getString(column);
        if (json == null || json.isEmpty() || json.equals("{}")) {
            return Map.of();
        }
        try {
            Map<String, String> attributes = Json.decode(json.getBytes(StandardCharsets.UTF_8), ATTRIBUTES);
            return attributes == null ? Map.of() : attributes;
        } catch (JacksonException e) {
            throw new StoreException(e);
        }
    }

    @Override
    public List<LogCount.Row> count(LogCount count, Interruption interruption) {
        StringBuilder keys = new StringBuilder("bucket");
        SqlRead read = new SqlRead().add(bucket() + " AS bucket, " + bodyBytes() + " AS line_bytes",
            count.origin(), count.width(), count.width());
        for (int i = 0; i < count.groupBy().size(); i++) {
            LogField field = count.groupBy().get(i);
            String value = field.kind() == LogField.Kind.LEVEL ? expression(field) : label(expression(field));
            read.add(", " + value + " AS g" + i);
            keys.append(", g").append(i);
        }
        where(read, count.filter());
        read.add(" LIMIT " + count.maxLines());
        List<LogCount.Row> rows = new ArrayList<>();
        long[] left = {count.maxGroupBytes()};
        new SqlRead().add("SELECT " + keys + ", count(*), sum(line_bytes) FROM (SELECT ").add(read)
            .add(") AS matched GROUP BY " + keys + " LIMIT " + count.maxRows())
            .run(database, interruption, row -> {
                List<String> values = new ArrayList<>();
                for (int i = 0; i < count.groupBy().size(); i++) {
                    byte[] value = bytes(row.getObject(i + 2));
                    left[0] -= value.length + 16;
                    if (value.length > LogCount.MAX_LABEL_BYTES || left[0] < 0) {
                        throw new LogCount.TooWideException();
                    }
                    values.add(ByteText.fromBytes(value));
                }
                int next = values.size() + 2;
                return rows.add(new LogCount.Row(row.getLong(1), values, row.getLong(next), row.getLong(next + 1)));
            });
        return rows;
    }

    private static byte[] bytes(Object value) {
        return value instanceof byte[] bytes ? bytes : String.valueOf(value).getBytes(StandardCharsets.UTF_8);
    }
}
