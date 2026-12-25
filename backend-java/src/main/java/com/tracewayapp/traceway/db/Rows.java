package com.tracewayapp.traceway.db;

import java.lang.reflect.RecordComponent;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * lit's {@code Insert[T]} and {@code Update[T]} for records: every component is a column ({@code createdAt} is
 * {@code created_at}), except {@code id}, which the database generates on insert.
 */
public final class Rows {
    private Rows() {}

    /** Inserts the record and returns the generated id. */
    public static int insert(JdbcClient jdbc, String table, Record row) {
        List<String> columns = components(row).map(Rows::column).toList();
        return bind(jdbc.sql("INSERT INTO " + table + " (" + String.join(", ", columns) + ") VALUES (:"
                + String.join(", :", columns) + ") RETURNING id"), row).query(Integer.class).single();
    }

    /** Writes every column of the row with the record's id. */
    public static void update(JdbcClient jdbc, String table, Record row) {
        String columns = components(row).map(it -> column(it) + " = :" + column(it)).collect(Collectors.joining(", "));
        RecordComponent id = Stream.of(row.getClass().getRecordComponents()).filter(it -> it.getName().equals("id"))
                .findFirst().orElseThrow();
        bind(jdbc.sql("UPDATE " + table + " SET " + columns + " WHERE id = :id"), row).param("id", value(row, id)).update();
    }

    private static Stream<RecordComponent> components(Record row) {
        return Stream.of(row.getClass().getRecordComponents()).filter(it -> !it.getName().equals("id"));
    }

    private static JdbcClient.StatementSpec bind(JdbcClient.StatementSpec statement, Record row) {
        components(row).forEach(it -> statement.param(column(it), value(row, it)));
        return statement;
    }

    private static Object value(Record row, RecordComponent component) {
        try {
            return component.getAccessor().invoke(row);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String column(RecordComponent c) {
        return c.getName().replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
    }
}
