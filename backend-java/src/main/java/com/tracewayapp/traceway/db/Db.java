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
    private Db() {}

    public static final String TX_KEY = "dbTx";

    private static Database main;
    private static Database telemetry;
    private static Connections.DuckDb duckDb;
    private static ClickHouse clickhouse;
    private static Storage storage;

    /** {@code db.Init}: opens the main database, then the telemetry store of the storage combination. */
    public static void init(Config cfg) throws Exception {
        storage = cfg.storage;
        duckDb = null;
        switch (cfg.storage) {
            case SQLITE -> {
                main = cfg.dbType.equals("sqlite") ? Connections.openSqliteMain(cfg) : Connections.openPostgres(cfg);
                if (cfg.dbType.equals("sqlite")) {
                    telemetry = Connections.openSqliteTelemetry(cfg);
                }
            }
            case DUCKDB -> {
                main = cfg.dbType.equals("sqlite") ? Connections.openSqliteMain(cfg) : Connections.openPostgres(cfg);
                if (cfg.dbType.equals("sqlite")) {
                    duckDb = Connections.openDuckDbTelemetry(cfg);
                    telemetry = duckDb.database();
                }
            }
            case PGCH -> {
                main = Connections.openPostgres(cfg);
                clickhouse = ClickHouse.fromConfig(cfg);
            }
        }
    }

    /** For tests: install databases directly. */
    public static void install(Database mainDb, Database telemetryDb, ClickHouse ch, Storage s) {
        main = mainDb;
        telemetry = telemetryDb;
        duckDb = null;
        clickhouse = ch;
        storage = s;
    }

    /** {@code migrations.Run}. */
    public static void migrate() throws Exception {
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

    private static void runMain() {
        if (main.dialect() == Dialect.SQLITE) {
            Migrations.runEmbedded(main, "sqlite", Migrations.SQLITE_TRACKING_DDL);
        } else {
            Migrations.runPostgres(main);
        }
    }

    public static Database main() {
        return main;
    }

    public static Dialect mainDialect() {
        return main.dialect();
    }

    public static boolean isSqlite() {
        return main.dialect() == Dialect.SQLITE;
    }

    public static Database telemetry() {
        return telemetry;
    }

    public static Connections.DuckDb duckDb() {
        return duckDb;
    }

    public static ClickHouse clickhouse() {
        return clickhouse;
    }

    public static Storage storage() {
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
    public static <T, X extends Exception> T transaction(HandleCallback<T, X> callback) throws X {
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
