package com.tracewayapp.traceway.telemetry.read;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

/**
 * A statement put together from fragments, each with the values of its {@code ?} placeholders. {@link EmbeddedSql} and
 * {@link ClickHouseSql} run it.
 */
public final class Sql {
    /** Turns a row into a value; null drops the row. */
    @FunctionalInterface
    public interface Mapper<T> {
        T map(Row row) throws SQLException;
    }

    @FunctionalInterface
    public interface Reader<T> {
        T read(ResultSet rows) throws SQLException;
    }

    private final StringBuilder text = new StringBuilder();
    private final List<Object> args = new ArrayList<>();

    public static Sql of(String text, Object... args) {
        return new Sql().add(text, args);
    }

    public Sql add(String fragment, Object... values) {
        text.append(fragment);
        args.addAll(Arrays.asList(values));
        return this;
    }

    public Sql add(Sql fragment) {
        text.append(fragment.text);
        args.addAll(fragment.args);
        return this;
    }

    public Sql addIf(boolean condition, String fragment, Object... values) {
        return condition ? add(fragment, values) : this;
    }

    /** {@code (?, ?, ?)} over the values. */
    public Sql addIn(Collection<?> values) {
        text.append('(').append(String.join(", ", Collections.nCopies(values.size(), "?"))).append(')');
        args.addAll(values);
        return this;
    }

    public String text() {
        return text.toString();
    }

    public List<Object> args() {
        return Collections.unmodifiableList(args);
    }
}
