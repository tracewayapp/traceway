package com.tracewayapp.traceway.db;

import com.tracewayapp.traceway.config.DatabaseSettings;
import com.tracewayapp.traceway.config.Log;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.duckdb.DuckDBConnection;
import org.springframework.dao.DataAccessException;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

/** Opens the databases, each with the pool and the options it needs. */
public final class Connections {
    private Connections() {}

    private static final int BUSY_TIMEOUT_MILLIS = 5000;
    static final int TELEMETRY_MAX_OPEN_CONNS = 4;
    static final int DUCKDB_MAX_READ_CONNS = 4;
    /** The newest format that the DuckDB of the Go server reads. */
    private static final String DUCKDB_FILE_FORMAT = "v1.5.0";

    /** The main SQLite database: one connection, WAL, foreign keys, 5 s busy timeout. */
    public static Database openSqliteMain(DatabaseSettings.Sqlite settings) {
        String path = settings.path();
        DataSource ds = sqlite(path, false, settings, 1, "main");
        Log.info("SQLite database opened at %s", path);
        return new Database("main", Dialect.SQLITE, ds, Database.TimeText.GO_STRING);
    }

    /** {@code traceway_telemetry.db} next to the main database: four connections and one for uploads, telemetry pragmas. */
    public static Database openSqliteTelemetry(DatabaseSettings.Sqlite settings) {
        String path = settings.path();
        String telemetry = path.equals(":memory:") ? ":memory:" : trimDb(path) + "_telemetry.db";
        boolean file = !path.equals(":memory:");
        if (file) {
            createWithAutoVacuum(telemetry);
        }
        DataSource ds = sqlite(telemetry, true, settings, file ? TELEMETRY_MAX_OPEN_CONNS : 1, "telemetry");
        Log.info("SQLite telemetry database opened at %s (page cache: %d MB per connection, up to %d connections)",
                telemetry, settings.cacheMegabytes(), TELEMETRY_MAX_OPEN_CONNS);
        Database writer = !file ? null : new Database("telemetry-writer", Dialect.SQLITE,
                sqlite(telemetry, true, settings, 1, "telemetry-writer"), Database.TimeText.FIXED_NANO);
        Database database = new Database("telemetry", Dialect.SQLITE, ds, Database.TimeText.FIXED_NANO, writer);
        if (file) {
            warnWithoutAutoVacuum(database, telemetry);
        }
        return database;
    }

    /**
     * Creates the file so that retention can give deleted pages back to the disk. SQLite takes the mode only while the file is empty,
     * so this runs before anything switches it to WAL. The file keeps the mode. Setting it on every connection would take the write
     * lock, and a read that opens a connection during a long delete would fail.
     */
    private static void createWithAutoVacuum(String path) {
        if (new File(path).length() > 0) {
            return;
        }
        SQLiteConfig config = new SQLiteConfig();
        config.setBusyTimeout(BUSY_TIMEOUT_MILLIS);
        try (Connection connection = config.createConnection("jdbc:sqlite:" + path); Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA auto_vacuum = incremental");
        } catch (SQLException e) {
            throw DatabaseException.of(e);
        }
    }

    private record Space(int autoVacuum, long unusedBytes) {}

    /** Only a full VACUUM turns the mode on in an older file. That rewrites the file, so it is left to the operator. */
    private static void warnWithoutAutoVacuum(Database telemetry, String path) {
        Space space;
        try {
            space = telemetry.jdbc().sql("""
                    SELECT auto_vacuum, freelist_count * page_size AS unused_bytes
                    FROM pragma_auto_vacuum, pragma_freelist_count, pragma_page_size""").query(Space.class).single();
        } catch (DataAccessException e) {
            Log.warn("could not read the free space of %s: %s", path, e.getMessage());
            return;
        }
        if (space.autoVacuum() == 0) {
            Log.warn("%s was created without auto-vacuum, so the file does not shrink when retention deletes rows (%d MB unused now)."
                    + " Convert it once: https://docs.tracewayapp.com/server/sqlite#reclaiming-disk-space",
                    path, space.unusedBytes() / (1024 * 1024));
        }
    }

    static String trimDb(String path) {
        return path.endsWith(".db") ? path.substring(0, path.length() - 3) : path;
    }

    private static DataSource sqlite(String path, boolean telemetry, DatabaseSettings.Sqlite settings, int max, String name) {
        SQLiteConfig sc = new SQLiteConfig();
        sc.setJournalMode(SQLiteConfig.JournalMode.WAL);
        sc.setBusyTimeout(BUSY_TIMEOUT_MILLIS);
        // The driver would read the id of every INSERT and keep that read open as long as the statement. SQLite forgets that it was
        // interrupted only when nothing is open, so one query cut off at its deadline would fail all later ones.
        sc.setGetGeneratedKeys(false);
        if (telemetry) {
            sc.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);
            sc.setCacheSize((int) -(settings.cacheMegabytes() * 1024));
            sc.setTempStore(SQLiteConfig.TempStore.MEMORY);
            sc.setPragma(SQLiteConfig.Pragma.MMAP_SIZE, "1073741824");
        } else {
            sc.enforceForeignKeys(true);
        }
        SQLiteDataSource sqlite = new SQLiteDataSource(sc);
        sqlite.setUrl("jdbc:sqlite:" + path);
        DataSource source = telemetry ? new PragmaDataSource(sqlite, "PRAGMA wal_autocheckpoint=50000") : sqlite;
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

    /** PostgreSQL, with 25 connections. */
    public static Database openPostgres(DatabaseSettings.Postgres settings) {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:postgresql://" + settings.host() + ":" + settings.port() + "/" + settings.database());
        hc.setUsername(settings.username());
        hc.setPassword(settings.password());
        hc.addDataSourceProperty("sslmode", settings.sslMode());
        if (settings.sslMode().startsWith("verify-")) {
            hc.addDataSourceProperty("sslfactory", SystemTrust.class.getName());
        }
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
    public static DuckDb openDuckDbTelemetry(DatabaseSettings settings) throws SQLException {
        String path = settings.sqlite().path();
        String telemetry = path.equals(":memory:") ? "" : trimDb(path) + "_telemetry.duckdb";
        Properties props = new Properties();
        props.setProperty("preserve_insertion_order", "false");
        props.setProperty("storage_compatibility_version", DUCKDB_FILE_FORMAT);
        limit(props, "memory_limit", settings.duckDb().memoryLimit());
        limit(props, "threads", settings.duckDb().threads());
        limit(props, "checkpoint_threshold", settings.duckDb().checkpointThreshold());
        DuckDBConnection primary = (DuckDBConnection) DriverManager.getConnection("jdbc:duckdb:" + telemetry, props);
        HikariConfig hc = new HikariConfig();
        hc.setDataSource(new DuplicatingDataSource(primary));
        hc.setPoolName("duckdb");
        hc.setMaximumPoolSize(DUCKDB_MAX_READ_CONNS);
        hc.setConnectionTimeout(TimeUnit.MINUTES.toMillis(10));
        hc.setMaxLifetime(0);
        Log.info("DuckDB telemetry database opened at %s", telemetry);
        return new DuckDb(primary, telemetry, new InstrumentedDataSource(new HikariDataSource(hc), Dialect.DUCKDB, "telemetry"));
    }

    private static void limit(Properties options, String name, String value) {
        if (!value.isEmpty()) {
            options.setProperty(name, value);
        }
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
            return columns.computeIfAbsent(table, name -> database().jdbc()
                    .sql("SELECT column_name, data_type, NOT is_nullable FROM duckdb_columns() WHERE table_name = :name"
                            + " ORDER BY column_index")
                    .param("name", name)
                    .query((row, _) -> new Column(row.getString(1), row.getString(2), row.getBoolean(3))).list());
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

    /** Runs a pragma sqlite-jdbc has no setting for on every new connection. */
    private static final class PragmaDataSource extends DelegatingDataSource {
        private final String pragma;

        PragmaDataSource(DataSource inner, String pragma) {
            super(inner);
            this.pragma = pragma;
        }

        @Override
        public Connection getConnection() throws SQLException {
            Connection c = inner.getConnection();
            try (Statement statement = c.createStatement()) {
                statement.execute(pragma);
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
