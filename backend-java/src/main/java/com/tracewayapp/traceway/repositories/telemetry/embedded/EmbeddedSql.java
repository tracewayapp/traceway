package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.repositories.telemetry.ReadDeadline;
import com.tracewayapp.traceway.repositories.telemetry.Row;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/** Runs a statement put together with {@link Sql} on the embedded telemetry store, under the current {@link ReadDeadline}. */
@Repository
@EmbeddedStorage
public class EmbeddedSql {
    private final Db db;

    EmbeddedSql(Db db) {
        this.db = db;
    }

    public <T> List<T> list(Sql sql, Sql.Mapper<T> mapper) {
        return read(sql, rows -> {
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

    /** The rows of a query with the columns {@code bucket}, in Unix seconds, and {@code value}. */
    List<TimePoint> points(Sql sql) {
        return list(sql, row -> new TimePoint(EmbeddedDialect.bucketTime(row), row.decimal("value")));
    }

    /** The first row, or null when there is none. */
    public <T> T first(Sql sql, Sql.Mapper<T> mapper) {
        return read(sql, rows -> rows.next() ? mapper.map(new Row(rows)) : null);
    }

    /** The first column of the first row; 0 without rows or for NULL. */
    public long number(Sql sql) {
        return read(sql, rows -> rows.next() ? rows.getLong(1) : 0L);
    }

    public <T> T read(Sql sql, Sql.Reader<T> reader) {
        ReadDeadline.check();
        try (Connection connection = db.telemetry().dataSource().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql.text())) {
            bind(statement, sql.args());
            try (ReadDeadline.Watch watch = ReadDeadline.watch(statement); ResultSet rows = statement.executeQuery()) {
                return reader.read(rows);
            }
        } catch (SQLException e) {
            throw ReadDeadline.failure(e);
        }
    }

    public int execute(Sql sql) {
        try (Connection connection = db.telemetry().dataSource().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql.text())) {
            bind(statement, sql.args());
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw ReadDeadline.failure(e);
        }
    }

    private void bind(PreparedStatement statement, List<Object> args) throws SQLException {
        boolean nativeTimes = db.storage() != Storage.SQLITE;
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
