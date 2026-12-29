package com.tracewayapp.traceway.db.clickhouse;

import com.tracewayapp.traceway.db.ClickHouse;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The column types of the tables that are written to, read from the server the first time each is. The Native format
 * needs them, and the migrations are the only other place that has them.
 */
public final class TableTypes {
    private final ClickHouse clickhouse;
    private final Map<String, Map<String, ColumnType>> tables = new ConcurrentHashMap<>();

    public TableTypes(ClickHouse clickhouse) {
        this.clickhouse = clickhouse;
    }

    public Map<String, ColumnType> of(String table) throws IOException {
        Map<String, ColumnType> known = tables.get(table);
        if (known != null) {
            return known;
        }
        // Blocks that were written at the same time are joined, so all of them need the types that came first.
        Map<String, ColumnType> loaded = load(table);
        known = tables.putIfAbsent(table, loaded);
        return known == null ? loaded : known;
    }

    private Map<String, ColumnType> load(String table) throws IOException {
        return clickhouse.lookup("SELECT name, type FROM system.columns WHERE database = currentDatabase() AND table = ?",
                List.of(table), null, rows -> {
                    Map<String, ColumnType> types = new HashMap<>();
                    while (rows.next()) {
                        String type = rows.text("type");
                        // A column no insert names, such as an aggregate state, may have a type that is not supported.
                        if (ColumnType.isSupported(type)) {
                            types.put(rows.text("name"), ColumnType.of(type));
                        }
                    }
                    if (types.isEmpty()) {
                        throw new IOException("the ClickHouse table " + table + " does not exist");
                    }
                    return types;
                });
    }
}
