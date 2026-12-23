package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.SqlTimes;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * A statement put together from fragments, each with the values of its {@code ?} placeholders, and run on the embedded
 * telemetry store under the current {@link ReadDeadline}.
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

    public <T> List<T> list(Mapper<T> mapper) {
        return read(rows -> {
            Row row = new Row(rows);
            List<T> result = new ArrayList<>();
            while (rows.next()) {
                T value = mapper.map(row);
                if (value != null) {
                    result.add(value);
                }
            }
            return result;
        });
    }

    /** The first row, or null when there is none. */
    public <T> T first(Mapper<T> mapper) {
        return read(rows -> rows.next() ? mapper.map(new Row(rows)) : null);
    }

    /** The first column of the first row; 0 without rows or for NULL. */
    public long number() {
        return read(rows -> rows.next() ? rows.getLong(1) : 0L);
    }

    public <T> T read(Reader<T> reader) {
        ReadDeadline.check();
        try (Connection connection = Db.telemetry().dataSource().getConnection();
                PreparedStatement statement = connection.prepareStatement(text.toString())) {
            bind(statement);
            try (ReadDeadline.Watch watch = ReadDeadline.watch(statement); ResultSet rows = statement.executeQuery()) {
                return reader.read(rows);
            }
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    public int execute() {
        try (Connection connection = Db.telemetry().dataSource().getConnection();
                PreparedStatement statement = connection.prepareStatement(text.toString())) {
            bind(statement);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    private static RuntimeException failure(SQLException e) {
        return ReadDeadline.passed() ? new DeadlineExceededException(e) : new TelemetryReadException(e);
    }

    private void bind(PreparedStatement statement) throws SQLException {
        boolean nativeTimes = Db.storage() != Storage.SQLITE;
        for (int i = 0; i < args.size(); i++) {
            switch (args.get(i)) {
                case Instant time when nativeTimes -> statement.setObject(i + 1, LocalDateTime.ofInstant(time, ZoneOffset.UTC));
                case Instant time -> statement.setString(i + 1, SqlTimes.fixedNano(time));
                case UUID id -> statement.setString(i + 1, id.toString());
                case Object value -> statement.setObject(i + 1, value);
                case null -> statement.setObject(i + 1, null);
            }
        }
    }
}
