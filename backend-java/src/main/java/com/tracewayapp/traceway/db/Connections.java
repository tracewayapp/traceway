package com.tracewayapp.traceway.db;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.duckdb.DuckDBConnection;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

import java.io.Closeable;
import java.io.IOException;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import javax.sql.DataSource;

/** Opens the databases of each storage combination the way {@code db.Init} does. */
public final class Connections {
    private Connections() {}

    static final int TELEMETRY_MAX_OPEN_CONNS = 4;
    static final int DEFAULT_TELEMETRY_CACHE_MB = 512;
    static final int DUCKDB_MAX_READ_CONNS = 4;

    /** The SQLite path of SQLITE_PATH, defaulting to ./traceway.db. */
    public static String sqlitePath(Config cfg) {
        return cfg.sqlitePath.isEmpty() ? "./traceway.db" : cfg.sqlitePath;
    }

    /** The main SQLite database: one connection, WAL, foreign keys, 5 s busy timeout. */
    public static Database openSqliteMain(Config cfg) {
        String path = sqlitePath(cfg);
        DataSource ds = sqlite(path, false, cfg, 1, "main");
        Log.logf("SQLite database opened at %s", path);
        return new Database("main", Dialect.SQLITE, ds, Database.TimeText.GO_STRING);
    }

    /** {@code traceway_telemetry.db} next to the main database: four connections, telemetry pragmas. */
    public static Database openSqliteTelemetry(Config cfg) {
        String path = sqlitePath(cfg);
        String telemetry = path.equals(":memory:") ? ":memory:" : trimDb(path) + "_telemetry.db";
        DataSource ds = sqlite(telemetry, true, cfg, path.equals(":memory:") ? 1 : TELEMETRY_MAX_OPEN_CONNS, "telemetry");
        Log.logf("SQLite telemetry database opened at %s (page cache: %d MB per connection, up to %d connections)",
                telemetry, telemetryCacheMB(cfg), TELEMETRY_MAX_OPEN_CONNS);
        return new Database("telemetry", Dialect.SQLITE, ds, Database.TimeText.FIXED_NANO);
    }

    static String trimDb(String path) {
        return path.endsWith(".db") ? path.substring(0, path.length() - 3) : path;
    }

    static long telemetryCacheMB(Config cfg) {
        return Config.sizeMB(cfg.sqliteCacheSizeMB, DEFAULT_TELEMETRY_CACHE_MB) / (1024 * 1024);
    }

    private static DataSource sqlite(String path, boolean telemetry, Config cfg, int max, String name) {
        SQLiteConfig sc = new SQLiteConfig();
        sc.setJournalMode(SQLiteConfig.JournalMode.WAL);
        sc.setBusyTimeout(5000);
        if (telemetry) {
            sc.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);
            sc.setCacheSize((int) -(telemetryCacheMB(cfg) * 1024));
            sc.setTempStore(SQLiteConfig.TempStore.MEMORY);
            sc.setPragma(SQLiteConfig.Pragma.MMAP_SIZE, "1073741824");
        } else {
            sc.enforceForeignKeys(true);
        }
        SQLiteDataSource sqlite = new SQLiteDataSource(sc);
        sqlite.setUrl("jdbc:sqlite:" + path);
        DataSource source = telemetry ? new PragmaDataSource(sqlite, List.of("PRAGMA auto_vacuum=incremental", "PRAGMA wal_autocheckpoint=50000")) : sqlite;
        HikariConfig hc = new HikariConfig();
        hc.setDataSource(source);
        hc.setPoolName("sqlite-" + name);
        hc.setMaximumPoolSize(max);
        hc.setMinimumIdle(max);
        hc.setConnectionTimeout(TimeUnit.HOURS.toMillis(1));
        hc.setMaxLifetime(0);
        hc.setIdleTimeout(0);
        return new InstrumentedDataSource(new HikariDataSource(hc), Dialect.SQLITE, name);
    }

    /** PostgreSQL (POSTGRES_*), 25 connections, like {@code initPostgres}. */
    public static Database openPostgres(Config cfg) {
        String port = cfg.postgresPort.isEmpty() ? "5432" : cfg.postgresPort;
        String ssl = cfg.postgresSSLMode.isEmpty() ? "disable" : cfg.postgresSSLMode;
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:postgresql://" + cfg.postgresHost + ":" + port + "/" + cfg.postgresDatabase);
        hc.setUsername(cfg.postgresUsername);
        hc.setPassword(cfg.postgresPassword);
        hc.addDataSourceProperty("sslmode", ssl);
        hc.addDataSourceProperty("ApplicationName", "traceway");
        hc.addDataSourceProperty("stringtype", "unspecified");
        hc.setConnectionInitSql("SET TIME ZONE 'UTC'");
        hc.setPoolName("postgres");
        hc.setMaximumPoolSize(25);
        // How often InstrumentedDataSource looks whether a caller waits for a busy pool or for a server that is gone.
        hc.setConnectionTimeout(250);
        // Hikari would otherwise derive the driver's limit for one connection attempt from that.
        hc.addDataSourceProperty("loginTimeout", "60");
        // Hikari trusts a connection used in the last 500 ms, so a server that restarted within them would fail requests.
        System.setProperty("com.zaxxer.hikari.aliveBypassWindowMs", "0");
        return new Database("main", Dialect.POSTGRES, new InstrumentedDataSource(new HikariDataSource(hc), Dialect.POSTGRES, "main"),
                Database.TimeText.NATIVE);
    }

    /** {@code traceway_telemetry.duckdb} next to the SQLite main database, a bounded read pool. */
    public static DuckDb openDuckDbTelemetry(Config cfg) throws SQLException {
        String path = sqlitePath(cfg);
        String telemetry = path.equals(":memory:") ? "" : trimDb(path) + "_telemetry.duckdb";
        Properties props = new Properties();
        props.setProperty("preserve_insertion_order", "false");
        if (!cfg.duckDBMemoryLimit.isBlank()) props.setProperty("memory_limit", cfg.duckDBMemoryLimit.trim());
        if (!cfg.duckDBThreads.isBlank()) props.setProperty("threads", cfg.duckDBThreads.trim());
        if (!cfg.duckDBCheckpointThreshold.isBlank()) props.setProperty("checkpoint_threshold", cfg.duckDBCheckpointThreshold.trim());
        DuckDBConnection primary = (DuckDBConnection) DriverManager.getConnection("jdbc:duckdb:" + telemetry, props);
        HikariConfig hc = new HikariConfig();
        hc.setDataSource(new DuplicatingDataSource(primary));
        hc.setPoolName("duckdb");
        hc.setMaximumPoolSize(DUCKDB_MAX_READ_CONNS);
        hc.setConnectionTimeout(TimeUnit.MINUTES.toMillis(10));
        hc.setMaxLifetime(0);
        Log.logf("DuckDB telemetry database opened at %s", telemetry);
        return new DuckDb(primary, telemetry, new InstrumentedDataSource(new HikariDataSource(hc), Dialect.DUCKDB, "telemetry"));
    }

    /** A DuckDB database: {@link #primary()} is the connection Appenders are created from. */
    public static final class DuckDb extends DatabaseHolder implements Closeable {
        /** @param type as DuckDB names it, such as VARCHAR; @param required whether it refuses NULL */
        public record Column(String name, String type, boolean required) {}

        private final DuckDBConnection primary;
        private final String path;
        private final Map<String, List<Column>> columns = new ConcurrentHashMap<>();

        DuckDb(DuckDBConnection primary, String path, DataSource ds) {
            super(new Database("telemetry", Dialect.DUCKDB, ds, Database.TimeText.NATIVE));
            this.primary = primary;
            this.path = path;
        }

        /** The database file; the write-ahead log is next to it with {@code .wal} appended. */
        public String path() {
            return path;
        }

        /** The database file is released once every connection from {@link #connect} is closed too. */
        @Override
        public void close() throws IOException {
            try {
                database().close();
                primary.close();
            } catch (SQLException e) {
                throw new IOException(e);
            }
        }

        /** A fresh connection to the same database, for an Appender ({@code DuckDBConnector.Connect}). */
        public DuckDBConnection connect() throws SQLException {
            return primary.duplicate();
        }

        /** The columns of a table in their stored order, in which an Appender takes values. The schema is final once migrated. */
        public List<Column> columns(String table) {
            return columns.computeIfAbsent(table, name -> database().withHandle(handle -> handle.createQuery(
                            "SELECT column_name, data_type, NOT is_nullable FROM duckdb_columns() WHERE table_name = :name"
                                    + " ORDER BY column_index").bind("name", name)
                    .map((row, context) -> new Column(row.getString(1), row.getString(2), row.getBoolean(3))).list()));
        }
    }

    /** Lets {@link DuckDb} be returned where a {@link Database} is expected. */
    public abstract static class DatabaseHolder {
        private final Database database;

        DatabaseHolder(Database database) {
            this.database = database;
        }

        public Database database() {
            return database;
        }
    }

    /** Runs pragmas sqlite-jdbc has no setting for on every new connection. */
    private static final class PragmaDataSource extends DelegatingDataSource {
        private final List<String> pragmas;

        PragmaDataSource(DataSource inner, List<String> pragmas) {
            super(inner);
            this.pragmas = pragmas;
        }

        @Override
        public Connection getConnection() throws SQLException {
            Connection c = inner.getConnection();
            try (java.sql.Statement st = c.createStatement()) {
                for (String p : pragmas) {
                    st.execute(p);
                }
            }
            return c;
        }
    }

    private static final class DuplicatingDataSource implements DataSource {
        private final DuckDBConnection primary;

        DuplicatingDataSource(DuckDBConnection primary) {
            this.primary = primary;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return primary.duplicate();
        }

        @Override
        public Connection getConnection(String u, String p) throws SQLException {
            return getConnection();
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {}

        @Override
        public void setLoginTimeout(int seconds) {}

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
