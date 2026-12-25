package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.models.telemetry.search.AttributeFilter;
import com.tracewayapp.traceway.models.telemetry.search.NameFilter;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Repository;

/** Conditions and expressions the ClickHouse reads share. */
@Repository
@ClickHouseStorage
public class ClickHouseConditions {
    /** The attributes column of the tables that keep it as JSON text, as a map. */
    static final String JSON_ATTRIBUTES = "JSONExtract(attributes, 'Map(String, String)')";

    private final ClickHouseSql clickHouseSql;

    ClickHouseConditions(ClickHouseSql clickHouseSql) {
        this.clickHouseSql = clickHouseSql;
    }

    /** The start of the bucket a row falls in. */
    static String bucket(int minutes) {
        return "toStartOfInterval(recorded_at, INTERVAL " + minutes + " MINUTE) AS bucket";
    }

    /** The same as whole seconds since the epoch. */
    static String epochBucket(String column, long seconds) {
        return "toInt64(toUnixTimestamp(toStartOfInterval(" + column + ", INTERVAL " + seconds + " second)))";
    }

    /** The rows of a query with the columns {@code bucket} and {@code value}, null for none. */
    List<TimePoint> series(Sql query) {
        return clickHouseSql.listOrNull(query, row -> new TimePoint(row.time("bucket"), row.decimal("value")));
    }

    /** Conditions to add to a {@code WHERE}, with {@code prefix} in front of the columns. */
    static Sql named(NameFilter filter, String prefix, String nameColumn) {
        String name = prefix + nameColumn;
        return Sql.of("")
                .addIf(!filter.search().isEmpty(), " AND positionCaseInsensitive(" + name + ", ?) > 0", filter.search())
                .addIf(filter.root().equals("root"), " AND " + prefix + "is_root = 1")
                .addIf(filter.root().equals("non_root"), " AND " + prefix + "is_root = 0")
                .addIf(!filter.method().isEmpty(), " AND startsWith(upper(" + name + "), ?)",
                        filter.method().toUpperCase(Locale.ROOT) + " ");
    }

    /** Matches some value of the map {@code attributes}. */
    static String anyValueContains(String attributes) {
        return "arrayExists(v -> positionCaseInsensitiveUTF8(v, ?) > 0, mapValues(" + attributes + "))";
    }

    /** Matches the entries of the map {@code attributes}; a filter without a key says nothing. */
    static Sql matching(List<AttributeFilter> filters, String attributes) {
        Sql sql = Sql.of("");
        for (AttributeFilter filter : filters) {
            if (!filter.key().isEmpty()) {
                sql.add(filter.exclude() ? " AND NOT (" : " AND (").add("mapContains(" + attributes + ", ?) AND ", filter.key())
                        .add(filter.contains() ? "positionCaseInsensitiveUTF8(" + attributes + "[?], ?) > 0)"
                                : attributes + "[?] = ?)", filter.key(), filter.value());
            }
        }
        return sql;
    }

    /** A LIKE pattern for texts that contain this one. ClickHouse has no ESCAPE clause: a backslash always escapes. */
    public static String containing(String text) {
        return "%" + text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }
}
