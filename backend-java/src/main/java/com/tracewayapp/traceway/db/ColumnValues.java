package com.tracewayapp.traceway.db;

import com.tracewayapp.traceway.json.RawJson;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * How the values of the server are kept in the columns of one database. SQLite has no type for times, ids and JSON, and
 * stores each in the form the earlier versions of the server have written.
 */
final class ColumnValues {
    /** Reads one column of the current row. */
    interface Reader {
        Object read(ResultSet row, int column) throws SQLException;
    }

    private final Dialect dialect;
    private final Database.TimeText timeText;

    ColumnValues(Dialect dialect, Database.TimeText timeText) {
        this.dialect = dialect;
        this.timeText = timeText;
    }

    /** What a parameter is handed to the driver as. */
    Object toColumn(Object value) {
        return switch (value) {
            case Instant time -> toColumn(time);
            case UUID id -> dialect == Dialect.POSTGRES ? id : id.toString();
            case RawJson json -> toColumn(json);
            case null, default -> value;
        };
    }

    private Object toColumn(Instant time) {
        return switch (timeText) {
            case GO_STRING -> SqlTimes.goString(time);
            case FIXED_NANO -> SqlTimes.fixedNano(time);
            case NATIVE -> dialect == Dialect.POSTGRES ? time.atOffset(ZoneOffset.UTC)
                    : LocalDateTime.ofInstant(time, ZoneOffset.UTC);
        };
    }

    /** SQLite keeps JSON as a BLOB, the only form in which the Go server reads it. */
    private Object toColumn(RawJson json) {
        RawJson value = json.text().isEmpty() ? RawJson.EMPTY_OBJECT : json;
        return dialect == Dialect.SQLITE ? value.bytes() : value.text();
    }

    /** Reads columns as values of a Java type. */
    Reader reader(Type type) {
        if (type instanceof ParameterizedType generic) {
            if (generic.getRawType() == List.class) {
                return (row, column) -> Database.stringList(row.getString(column));
            }
            if (generic.getRawType() == Map.class) {
                return (row, column) -> Database.stringMap(row.getString(column));
            }
        }
        return switch (type.getTypeName()) {
            case "java.lang.String" -> ResultSet::getString;
            case "int" -> ResultSet::getInt;
            case "long" -> ResultSet::getLong;
            case "double" -> ResultSet::getDouble;
            case "boolean" -> ResultSet::getBoolean;
            case "java.lang.Integer" -> (row, column) -> unlessNull(row, row.getInt(column));
            case "java.lang.Long" -> (row, column) -> unlessNull(row, row.getLong(column));
            case "java.lang.Double" -> (row, column) -> unlessNull(row, row.getDouble(column));
            case "java.lang.Boolean" -> (row, column) -> unlessNull(row, row.getBoolean(column));
            case "byte[]" -> ResultSet::getBytes;
            case "java.time.Instant" -> dialect == Dialect.DUCKDB
                    ? (row, column) -> Database.instant(row.getObject(column, LocalDateTime.class))
                    : (row, column) -> Database.instant(row.getObject(column));
            case "java.util.UUID" -> (row, column) -> Database.uuid(row.getObject(column));
            case "com.tracewayapp.traceway.json.RawJson" -> (row, column) -> {
                String text = row.getString(column);
                return text == null ? null : new RawJson(text);
            };
            default -> throw new IllegalArgumentException("no column is read as " + type.getTypeName());
        };
    }

    private static Object unlessNull(ResultSet row, Object value) throws SQLException {
        return row.wasNull() ? null : value;
    }
}
