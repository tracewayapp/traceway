package com.tracewayapp.traceway.db;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import java.util.List;

/**
 * The open databases and their transactions.
 *
 * <ul>
 *   <li>{@link #main()}: the relational database (SQLite or PostgreSQL), always used in transactions.</li>
 *   <li>{@link #telemetry()}: the embedded telemetry database (SQLite or DuckDB); null on ClickHouse.</li>
 *   <li>{@link #clickhouse()}: the ClickHouse client; null on the embedded builds.</li>
 * </ul>
 */
public final class Db {
    private final Database main;
    private final Database telemetry;
    private final Connections.DuckDb duckDb;
    private final ClickHouse clickhouse;
    private final Storage storage;

    private Db(Storage storage, Database main, Database telemetry, Connections.DuckDb duckDb, ClickHouse clickhouse) {
        this.storage = storage;
        this.main = main;
        this.telemetry = telemetry;
        this.duckDb = duckDb;
        this.clickhouse = clickhouse;
    }

    /** Databases that are open already. A main database alone will do for what needs no telemetry. */
    public static Db of(Storage storage, Database main, Database telemetry, ClickHouse clickhouse) {
        return new Db(storage, main, telemetry, null, clickhouse);
    }

    public static Db open(Config cfg) throws Exception {
        return open(cfg, AsyncInserts.OFF);
    }

    /** Opens the main database, then the telemetry store of the storage combination. */
    public static Db open(Config cfg, AsyncInserts asyncInserts) throws Exception {
        if (cfg.storage() == Storage.PGCH) {
            return of(cfg.storage(), Connections.openPostgres(cfg.database().postgres()), null, ClickHouse.of(cfg.database().clickHouse(), asyncInserts));
        }
        if (cfg.database().usesPostgres()) {
            return of(cfg.storage(), Connections.openPostgres(cfg.database().postgres()), null, null);
        }
        Database main = Connections.openSqliteMain(cfg.database().sqlite());
        if (cfg.storage() == Storage.SQLITE) {
            return of(cfg.storage(), main, Connections.openSqliteTelemetry(cfg.database().sqlite()), null);
        }
        Connections.DuckDb duckDb = Connections.openDuckDbTelemetry(cfg.database());
        return new Db(cfg.storage(), main, duckDb.database(), duckDb, null);
    }

    public void migrate() throws Exception {
        migrate(List.of());
    }

    /** @param application the PostgreSQL tables of an application that adds to the server */
    public void migrate(List<PostgresMigrations> application) throws Exception {
        switch (storage) {
            case SQLITE -> {
                migrateMain(application);
                if (telemetry != null) {
                    Migrations.runEmbedded(telemetry, "sqlite_telemetry", Migrations.SQLITE_TRACKING_DDL);
                }
            }
            case DUCKDB -> {
                migrateMain(application);
                if (telemetry != null) {
                    Migrations.runEmbedded(telemetry, "duckdb_telemetry", Migrations.DUCKDB_TRACKING_DDL);
                }
            }
            case PGCH -> {
                // ClickHouse has no lock of its own: of two servers that start together, both would apply a migration.
                main.inTransaction(() -> {
                    lockForTransaction(PostgresMigrations.LOCK);
                    Migrations.runClickHouse(clickhouse);
                    return null;
                });
                Migrations.runPostgres(main, application);
            }
        }
    }

    private void migrateMain(List<PostgresMigrations> application) {
        if (main.dialect() == Dialect.SQLITE) {
            Migrations.runEmbedded(main, "sqlite", Migrations.SQLITE_TRACKING_DDL);
        } else {
            Migrations.runPostgres(main, application);
        }
    }

    public Database main() {
        return main;
    }

    public Dialect mainDialect() {
        return main.dialect();
    }

    public boolean isSqlite() {
        return main.dialect() == Dialect.SQLITE;
    }

    public Database telemetry() {
        return telemetry;
    }

    public Connections.DuckDb duckDb() {
        return duckDb;
    }

    public ClickHouse clickhouse() {
        return clickhouse;
    }

    public Storage storage() {
        return storage;
    }

    /** As {@link Database#inTransaction} on the main database. */
    public <T, X extends Exception> T transaction(Database.Work<T, X> work) throws X {
        return main.inTransaction(work);
    }

    /**
     * Waits for the other instances on the same PostgreSQL that hold the lock and keeps it until the transaction ends. SQLite
     * has one instance, whose transactions run one after another anyway.
     */
    public void lockForTransaction(long lock) {
        if (!isSqlite()) {
            main.jdbc().sql("SELECT pg_advisory_xact_lock(:lock)").param("lock", lock).query().listOfRows();
        }
    }
}
