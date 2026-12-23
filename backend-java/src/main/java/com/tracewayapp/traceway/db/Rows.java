package com.tracewayapp.traceway.db;

import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.statement.Update;

/**
 * lit's {@code Insert[T]} and {@code Update[T]} for records: every component is a column ({@code createdAt} is
 * {@code created_at}), except {@code id}, which the database generates on insert.
 */
public final class Rows {
    private Rows() {}

    /** Inserts the record and returns the generated id. */
    public static int insert(Handle tx, String table, Record row) {
        List<String> columns = new ArrayList<>();
        for (RecordComponent c : row.getClass().getRecordComponents()) {
            if (!c.getName().equals("id")) {
                columns.add(column(c));
            }
        }
        Update u = tx.createUpdate("INSERT INTO " + table + " (" + String.join(", ", columns) + ") VALUES (:"
                + String.join(", :", columns) + ")");
        bind(u, row, false);
        return u.executeAndReturnGeneratedKeys("id").mapTo(Integer.class).one();
    }

    /** Writes every column of the row with the record's id. */
    public static void update(Handle tx, String table, Record row) {
        List<String> sets = new ArrayList<>();
        for (RecordComponent c : row.getClass().getRecordComponents()) {
            if (!c.getName().equals("id")) {
                sets.add(column(c) + " = :" + column(c));
            }
        }
        Update u = tx.createUpdate("UPDATE " + table + " SET " + String.join(", ", sets) + " WHERE id = :id");
        bind(u, row, true);
        u.execute();
    }

    private static void bind(Update u, Record row, boolean withId) {
        for (RecordComponent c : row.getClass().getRecordComponents()) {
            if (c.getName().equals("id") && !withId) {
                continue;
            }
            try {
                u.bindByType(column(c), c.getAccessor().invoke(row), c.getGenericType());
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private static String column(RecordComponent c) {
        return c.getName().replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
    }
}
