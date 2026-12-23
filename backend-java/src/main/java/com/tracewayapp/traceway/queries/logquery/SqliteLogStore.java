package com.tracewayapp.traceway.queries.logquery;

import com.fasterxml.jackson.core.type.TypeReference;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.sql.SqlRead;
import com.tracewayapp.traceway.queries.sql.StoreException;
import com.tracewayapp.traceway.queries.sql.StoredTimes;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** Logs of the SQLite telemetry store, which keeps attributes as JSON. */
public final class SqliteLogStore implements LogStore {
    private static final TypeReference<Map<String, String>> ATTRIBUTES = new TypeReference<>() {};
    /** The stored time as nanoseconds since 1970: it is always written with nine digits after the seconds. */
    private static final String NANOS = "(CAST(strftime('%s', substr(timestamp, 1, 19)) AS INTEGER) * 1000000000"
        + " + CAST(substr(timestamp, 21, 9) AS INTEGER))";

    private final Database database;

    public SqliteLogStore(Database database) {
        this.database = database;
    }

    /** The key of an attribute is alphanumeric, so it is written into the JSON path as it is. */
    private static String expression(LogField field) {
        return switch (field.kind()) {
            case SERVICE -> "service_name";
            case LEVEL -> "(" + LogLevel.SQL + ")";
            case ATTRIBUTE -> {
                String path = "'$.\"" + field.key() + "\"'";
                yield "COALESCE(NULLIF(json_extract(resource_attributes, " + path + "), ''), NULLIF(json_extract(log_attributes, "
                    + path + "), ''), NULLIF(json_extract(scope_attributes, " + path + "), ''), '')";
            }
        };
    }

    private static void where(SqlRead read, LogFilter filter) {
        read.add(" FROM log_records WHERE project_id = ? AND timestamp > ? AND timestamp <= ?",
            filter.projectId().toString(), SqlTimes.fixedNano(filter.after()), SqlTimes.fixedNano(filter.until()));
        filter.where(read, SqliteLogStore::expression, "INSTR(body, ?)");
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
        read.run(database, interruption, row -> reader.test(line(row)));
    }

    private static LogLine line(ResultSet row) throws SQLException {
        return new LogLine(StoredTimes.epochNanos(row.getString(1)), text(row, 2), text(row, 3), text(row, 4), row.getInt(5),
            text(row, 6), text(row, 7), attributes(row, 8), text(row, 9), attributes(row, 10), attributes(row, 11));
    }

    private static String text(ResultSet row, int column) throws SQLException {
        String text = row.getString(column);
        return text == null ? "" : text;
    }

    private static Map<String, String> attributes(ResultSet row, int column) throws SQLException {
        String json = row.getString(column);
        if (json == null || json.isEmpty() || json.equals("{}")) {
            return Map.of();
        }
        try {
            Map<String, String> attributes = GoJson.decode(json.getBytes(StandardCharsets.UTF_8), ATTRIBUTES);
            return attributes == null ? Map.of() : attributes;
        } catch (IOException e) {
            throw new StoreException(e);
        }
    }

    @Override
    public List<LogCount.Row> count(LogCount count, Interruption interruption) {
        StringBuilder keys = new StringBuilder("bucket");
        SqlRead read = new SqlRead().add("(" + NANOS + " - ? + ? - 1) / ? AS bucket, length(CAST(body AS BLOB)) AS line_bytes",
            count.origin(), count.width(), count.width());
        for (int i = 0; i < count.groupBy().size(); i++) {
            LogField field = count.groupBy().get(i);
            // substr of a TEXT stops at an embedded NUL and one of an empty BLOB is NULL. One byte past the limit marks a value
            // that was cut.
            String value = field.kind() == LogField.Kind.LEVEL ? expression(field)
                : "coalesce(substr(CAST(" + expression(field) + " AS BLOB), 1, " + (LogCount.MAX_LABEL_BYTES + 1) + "), '')";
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
                    values.add(GoStrings.fromBytes(value));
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
