package com.tracewayapp.traceway.repositories.telemetry.sql;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.ResultRows;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.repositories.telemetry.DeadlineExceededException;
import com.tracewayapp.traceway.repositories.telemetry.ReadCanceledException;
import com.tracewayapp.traceway.repositories.telemetry.ReadDeadline;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import com.tracewayapp.traceway.repositories.telemetry.TelemetryReadException;
import com.tracewayapp.traceway.repositories.telemetry.clickhouse.ClickHouseSql;
import java.io.IOException;
import java.util.function.Supplier;
import org.springframework.stereotype.Repository;

/** Runs the reads of a query on ClickHouse and stops them when the query is interrupted. */
@Repository
@ClickHouseStorage
public class ClickHouseRead {
    private final ClickHouseSql clickHouseSql;

    ClickHouseRead(ClickHouseSql clickHouseSql) {
        this.clickHouseSql = clickHouseSql;
    }

    /** Handles one row; returns false to stop reading. */
    @FunctionalInterface
    public interface RowReader {
        boolean read(ResultRows row) throws IOException;
    }

    private static final String WHERE = "storage read";
    private static final int ROWS_BETWEEN_CHECKS = 1024;

    /** Reads the rows one by one, throwing {@link StoreException} when the database fails. */
    public void run(SqlRead read, Interruption interruption, RowReader reader) {
        within(interruption, () -> clickHouseSql.read(Sql.of(read.text(), read.arguments().toArray()), rows -> {
            int count = 0;
            while (rows.next()) {
                if (++count % ROWS_BETWEEN_CHECKS == 0) {
                    interruption.check(WHERE);
                }
                if (!reader.read(rows)) {
                    break;
                }
            }
            return null;
        }));
    }

    /** Runs reads that go through {@link ClickHouseSql}. */
    public static <T> T within(Interruption interruption, Supplier<T> reads) {
        interruption.check(WHERE);
        try {
            return ReadDeadline.within(interruption, reads::get);
        } catch (DeadlineExceededException | ReadCanceledException e) {
            interruption.check(WHERE);
            throw new StoreException(e);
        } catch (TelemetryReadException e) {
            interruption.check(WHERE);
            throw new StoreException(e.getCause());
        }
    }
}
