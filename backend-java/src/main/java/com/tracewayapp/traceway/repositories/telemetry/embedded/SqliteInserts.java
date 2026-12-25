package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.SqliteStorage;
import java.util.List;
import org.springframework.stereotype.Repository;

/** New rows in SQLite: all of them or none. */
@Repository
@SqliteStorage
class SqliteInserts implements RowWriter {
    private final EmbeddedInserts embeddedInserts;

    SqliteInserts(EmbeddedInserts embeddedInserts) {
        this.embeddedInserts = embeddedInserts;
    }

    @Override
    public <T> List<T> write(TableRows<T> table, List<T> rows) {
        embeddedInserts.run("INSERT INTO " + table.table() + " (" + table.columns() + ") VALUES ("
                + "?,".repeat(table.columnNames().size() - 1) + "?)", rows, table.values());
        return List.of();
    }
}
