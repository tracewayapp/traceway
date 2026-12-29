package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.ClickHouse;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.NativeBlock;
import com.tracewayapp.traceway.repositories.telemetry.SharedWrites;
import com.tracewayapp.traceway.repositories.telemetry.TelemetryWriteException;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.springframework.stereotype.Repository;

/** Bulk writes to ClickHouse, which makes a part of a table out of every insert: those that wait become one. */
@Repository
@ClickHouseStorage
class ClickHouseInserts {
    /** An insert of this many rows is worth a part of its own and does not wait for others. */
    private static final int LARGE = 1000;
    /** How many groups are written into a table at the same time once they are full. */
    private static final int TURNS = 2;

    private final Db db;
    private final Map<InsertStatement, SharedWrites<Block>> tables = new ConcurrentHashMap<>();

    ClickHouseInserts(Db db) {
        this.db = db;
    }

    private record Block(byte[] data, int rows) {}

    /** Inserts every row or none. {@code values} returns a row's values in column order. */
    <T> void insert(InsertStatement insert, List<T> rows, Function<T, Object[]> values) {
        if (rows.isEmpty()) {
            return;
        }
        Block block;
        try {
            block = new Block(db.clickhouse().encode(insert, rows, values), rows.size());
        } catch (IOException e) {
            throw new TelemetryWriteException(e);
        }
        insert(insert, block);
    }

    /** An empty block for rows of the insert. */
    NativeBlock block(InsertStatement insert) throws IOException {
        return db.clickhouse().block(insert);
    }

    /** Inserts every row of a block in the Native format or none. */
    void insert(InsertStatement insert, byte[] block, int rows) {
        if (rows > 0) {
            insert(insert, new Block(block, rows));
        }
    }

    private void insert(InsertStatement insert, Block block) {
        if (block.rows() >= LARGE) {
            insert(insert, List.of(block));
            return;
        }
        tables.computeIfAbsent(insert, table -> new SharedWrites<>(TURNS, Block::rows, ClickHouseInserts::isRefused,
                blocks -> insert(table, blocks))).add(block);
    }

    /** Without an answer of the server nobody knows what it stored. */
    private static boolean isRefused(Throwable failure) {
        return failure.getCause() instanceof ClickHouse.ClickHouseException e && e.code() != null && !e.transient_();
    }

    private void insert(InsertStatement insert, List<Block> blocks) {
        try {
            db.clickhouse().insert(insert, blocks.stream().map(Block::data).toList(), null);
        } catch (IOException e) {
            throw new TelemetryWriteException(e);
        }
    }
}
