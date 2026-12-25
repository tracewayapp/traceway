package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.db.Connections;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.InstrumentedDataSource;
import com.tracewayapp.traceway.models.health.ClickHouseHealth;
import com.tracewayapp.traceway.models.health.DuckDbStats;
import com.tracewayapp.traceway.repositories.telemetry.StorageHealthRepository;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
public class EmbeddedStorageHealthRepository implements StorageHealthRepository {
    private final Db db;

    EmbeddedStorageHealthRepository(Db db) {
        this.db = db;
    }

    @Override
    public ClickHouseHealth clickHouse() {
        return ClickHouseHealth.NONE;
    }

    @Override
    public @Nullable DuckDbStats duckDb() {
        Connections.DuckDb duckDb = db.duckDb();
        if (duckDb == null) {
            return null;
        }
        InstrumentedDataSource.PoolStats pool = ((InstrumentedDataSource) db.telemetry().dataSource()).stats();
        return new DuckDbStats(size(duckDb.path()), size(duckDb.path() + ".wal"), memoryUsed(db.telemetry()), pool.inUse(),
                pool.waits(), pool.waitedNanos() / 1_000_000);
    }

    private static long memoryUsed(Database telemetry) {
        try {
            return telemetry.jdbc().sql("SELECT COALESCE(CAST(SUM(memory_usage_bytes) AS BIGINT), 0) FROM duckdb_memory()")
                    .query(Long.class).single();
        } catch (DataAccessException e) {
            return 0;
        }
    }

    private static long size(String file) {
        try {
            return Files.size(Path.of(file));
        } catch (IOException e) {
            return 0;
        }
    }
}
