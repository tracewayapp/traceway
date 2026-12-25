package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.ClickHouse;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.ResultRows;
import com.tracewayapp.traceway.repositories.telemetry.ReadDeadline;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import com.tracewayapp.traceway.repositories.telemetry.TelemetryReadException;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.springframework.stereotype.Repository;

/** Runs a statement put together with {@link Sql} on ClickHouse, under the current {@link ReadDeadline}. */
@Repository
@ClickHouseStorage
public class ClickHouseSql {
    private final Db db;

    ClickHouseSql(Db db) {
        this.db = db;
    }

    /** Turns a row into a value; null drops the row. */
    @FunctionalInterface
    public interface Mapper<T> {
        T map(ResultRows row) throws IOException;
    }

    public <T> List<T> list(Sql sql, Mapper<T> mapper) {
        return read(sql, rows -> {
            List<T> result = new ArrayList<>();
            while (rows.next()) {
                T value = mapper.map(rows);
                if (value != null) {
                    result.add(value);
                }
            }
            return result;
        });
    }

    /** The rows, or null when there are none, which the API answers as {@code null}. */
    public <T> List<T> listOrNull(Sql sql, Mapper<T> mapper) {
        List<T> result = list(sql, mapper);
        return result.isEmpty() ? null : result;
    }

    /** The first row, or null when there is none. */
    public <T> T first(Sql sql, Mapper<T> mapper) {
        return read(sql, rows -> rows.next() ? mapper.map(rows) : null);
    }

    /** The first column of the first row; 0 without rows or for NULL. */
    public long number(Sql sql) {
        return read(sql, rows -> rows.next() ? rows.firstNumber() : 0L);
    }

    public <T> T read(Sql sql, ClickHouse.Reader<T> reader) {
        ReadDeadline.check();
        Duration limit = ReadDeadline.left();
        try (ReadDeadline.Watch watch = ReadDeadline.watchThread()) {
            return db.clickhouse().read(sql.text(), sql.args(), limit, reader);
        } catch (IOException e) {
            throw ReadDeadline.failure(e);
        }
    }

    /** For rows the server itself makes up; what clients send goes through the stores. */
    public <T> void insert(InsertStatement insert, List<T> rows, Function<T, Object[]> values) {
        try {
            db.clickhouse().insert(insert, rows, values, ReadDeadline.left());
        } catch (IOException e) {
            throw new TelemetryReadException(e);
        }
    }

    public void execute(Sql sql) {
        execute(sql, Map.of());
    }

    public void execute(Sql sql, Map<String, String> settings) {
        try {
            db.clickhouse().exec(sql.text(), sql.args(), settings);
        } catch (IOException e) {
            throw new TelemetryReadException(e);
        }
    }
}
