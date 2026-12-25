package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.StoredRow;
import com.tracewayapp.traceway.json.RawJson;
import java.sql.Blob;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** One result row, with the value conventions of the embedded telemetry stores. */
public record Row(ResultSet columns) implements StoredRow {
    @Override
    public String text(String column) throws SQLException {
        String value = columns.getString(column);
        return value == null ? "" : value;
    }

    /** Null stays null. */
    public String textOrNull(String column) throws SQLException {
        return columns.getString(column);
    }

    @Override
    public long number(String column) throws SQLException {
        return columns.getLong(column);
    }

    public int integer(String column) throws SQLException {
        return columns.getInt(column);
    }

    @Override
    public double decimal(String column) throws SQLException {
        double value = columns.getDouble(column);
        // DuckDB hands NULL out as NaN.
        return columns.wasNull() ? 0 : value;
    }

    public boolean flag(String column) throws SQLException {
        return columns.getObject(column) instanceof Boolean flag ? flag : columns.getLong(column) != 0;
    }

    public boolean isNull(String column) throws SQLException {
        return columns.getObject(column) == null;
    }

    public byte[] bytes(String column) throws SQLException {
        return columns.getObject(column) instanceof Blob blob ? blob.getBytes(1, (int) blob.length()) : columns.getBytes(column);
    }

    /** Null when the column is NULL. */
    public Instant time(String column) throws SQLException {
        return Database.storedInstant(columns, column);
    }

    @Override
    public UUID uuid(String column) throws SQLException {
        return Database.uuid(columns.getObject(column));
    }

    static Map<String, String> attributes(String json) {
        Map<String, String> map = Database.stringMap(json);
        return map == null || map.isEmpty() ? null : map;
    }

    /** An attribute map; one without entries is null, as the Go server reads it. */
    public Map<String, String> map(String column) throws SQLException {
        return attributes(columns.getString(column));
    }

    /** An attribute map as its stored JSON; null without entries, like {@link #map}. */
    public RawJson json(String column) throws SQLException {
        String value = columns.getString(column);
        return value == null || value.isEmpty() || value.equals("{}") || value.equals("null") ? null : new RawJson(value);
    }

    /** A comma-separated list ({@code tool_names}) without its empty entries; null when nothing is left. */
    public List<String> csv(String column) throws SQLException {
        String value = columns.getString(column);
        if (value == null) {
            return null;
        }
        List<String> values = Arrays.stream(value.split(",")).filter(entry -> !entry.isEmpty()).toList();
        return values.isEmpty() ? null : values;
    }
}
