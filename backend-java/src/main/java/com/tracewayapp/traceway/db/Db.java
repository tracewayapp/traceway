package com.tracewayapp.traceway.db;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.http.Ctx;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.HandleCallback;

/**
 * The Go {@code db} package: the open databases and the transaction helpers.
 *
 * <ul>
 *   <li>{@link #main()}: the relational database (SQLite or PostgreSQL), always used in transactions.</li>
 *   <li>{@link #telemetry()}: the embedded telemetry database (SQLite or DuckDB); null on ClickHouse.</li>
 *   <li>{@link #clickhouse()}: the ClickHouse client; null on the embedded builds.</li>
 * </ul>
 */
public final class Db {
    public static final String TX_KEY = "dbTx";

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

    /** {@code db.Init}: opens the main database, then the telemetry store of the storage combination. */
    public static Db open(Config cfg) throws Exception {
        if (cfg.storage == Storage.PGCH) {
            return of(cfg.storage, Connections.openPostgres(cfg), null, ClickHouse.fromConfig(cfg));
        }
        if (!cfg.dbType.equals("sqlite")) {
            return of(cfg.storage, Connections.openPostgres(cfg), null, null);
        }
        Database main = Connections.openSqliteMain(cfg);
        if (cfg.storage == Storage.SQLITE) {
            return of(cfg.storage, main, Connections.openSqliteTelemetry(cfg), null);
        }
        Connections.DuckDb duckDb = Connections.openDuckDbTelemetry(cfg);
        return new Db(cfg.storage, main, duckDb.database(), duckDb, null);
    }

    /** {@code migrations.Run}. */
    public void migrate() throws Exception {
        switch (storage) {
            case SQLITE -> {
                runMain();
                if (telemetry != null) {
                    Migrations.runEmbedded(telemetry, "sqlite_telemetry", Migrations.SQLITE_TRACKING_DDL);
                }
            }
            case DUCKDB -> {
                runMain();
                if (telemetry != null) {
                    Migrations.runEmbedded(telemetry, "duckdb_telemetry", Migrations.DUCKDB_TRACKING_DDL);
                }
            }
            case PGCH -> {
                Migrations.runClickHouse(clickhouse);
                Migrations.runPostgres(main);
            }
        }
    }

    private void runMain() {
        if (main.dialect() == Dialect.SQLITE) {
            Migrations.runEmbedded(main, "sqlite", Migrations.SQLITE_TRACKING_DDL);
        } else {
            Migrations.runPostgres(main);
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

    /** {@code db.GetTx(c)}: the transaction {@code Transactional} opened for this request. */
    public static Handle tx(Ctx c) {
        Handle h = c.get(TX_KEY);
        if (h == null) {
            throw new IllegalStateException("Transactional middleware must be applied");
        }
        return h;
    }

    /**
     * {@code db.ExecuteTransaction}: a main-database transaction that commits when the callback returns and rolls
     * back when it throws. Never call it inside a {@code Transactional} route: on SQLite the request already holds the
     * only connection (use {@link #tx(Ctx)}).
     */
    public <T, X extends Exception> T transaction(HandleCallback<T, X> callback) throws X {
        return main.inTransaction(callback);
    }

    /** {@code middleware.OnCommit}: runs once the request's transaction committed. */
    public static void onCommit(Ctx c, Runnable hook) {
        java.util.List<Runnable> hooks = c.computeIfAbsent(TxHooks.KEY, java.util.ArrayList::new);
        hooks.add(hook);
    }

    /** Hooks queued by {@link #onCommit}. */
    public static final class TxHooks {
        public static final String KEY = "txCommitHooks";

        private TxHooks() {}
    }
}
