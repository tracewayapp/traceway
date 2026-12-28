package com.tracewayapp.traceway.db;

import com.tracewayapp.traceway.json.ComparedJson;
import com.tracewayapp.traceway.json.Json;
import java.io.Closeable;
import java.io.IOException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectReader;

/**
 * One SQL database, the main one or an embedded telemetry store. Its {@link #jdbc client} writes and reads times, ids and lists as
 * the Go server does ({@link ColumnValues}) and maps rows to records ({@link RecordMapper}).
 */
public final class Database implements Closeable {
    /** Enough for all statements of the server; the parameters of each are looked up once. */
    private static final int PARSED_STATEMENTS = 2048;

    /** How an {@link Instant} argument is written to a text-typed time column. */
    public enum TimeText {
        /** What modernc.org/sqlite writes (main SQLite database). */
        GO_STRING,
        /** {@code 2006-01-02T15:04:05.000000000Z} (SQLite telemetry {@code SQLiteTime}). */
        FIXED_NANO,
        /** Native timestamp types (PostgreSQL, DuckDB). */
        NATIVE
    }

    private final JdbcTemplate statements;
    private final JdbcClient jdbc;
    private final PlatformTransactionManager transactionManager;
    private final Dialect dialect;
    private final DataSource dataSource;
    private final String name;
    private final TimeText timeText;
    private final Database writer;

    public Database(String name, Dialect dialect, DataSource dataSource, TimeText timeText) {
        this(name, dialect, dataSource, timeText, null);
    }

    /** @param writer the same database for {@link #writer()}, null for one that writes on any of its connections */
    Database(String name, Dialect dialect, DataSource dataSource, TimeText timeText, Database writer) {
        this.writer = writer;
        this.name = name;
        this.dialect = dialect;
        this.dataSource = dataSource;
        this.timeText = timeText;
        this.statements = new JdbcTemplate();
        statements.setDataSource(dataSource);
        statements.setExceptionTranslator((_, _, error) -> DatabaseException.of(error));
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(statements);
        named.setCacheLimit(PARSED_STATEMENTS);
        this.jdbc = new RecordJdbcClient(JdbcClient.create(named), new ColumnValues(dialect, timeText));
        this.transactionManager = new TransactionManager(dataSource);
    }

    /**
     * The database on the connection for frequent writes. SQLite forgets the pages a connection has read as soon as another one
     * writes, so writes that take turns on the connections of a pool read the ends of all indexes again each time.
     */
    public Database writer() {
        return writer == null ? this : writer;
    }

    /** Takes part in the transaction of the thread, if there is one. */
    public JdbcClient jdbc() {
        return jdbc;
    }

    /** For what needs the connection itself, such as a batch. It is the one of the transaction, if there is one. */
    public <T> T onConnection(ConnectionCallback<T> work) {
        return statements.execute(work);
    }

    /** Runs the text as it is; {@link #jdbc} would take {@code :name} in it for a parameter. */
    public void execute(String sql) {
        statements.execute(sql);
    }

    /** Runs the work on a single connection of the pool, for locks that last as long as their connection. */
    public void onOneConnection(Consumer<Database> work) {
        try (Connection connection = dataSource.getConnection()) {
            work.accept(new Database(name, dialect, new SingleConnectionDataSource(connection, true), timeText));
        } catch (SQLException e) {
            throw DatabaseException.of(e);
        }
    }

    public PlatformTransactionManager transactionManager() {
        return transactionManager;
    }

    public Dialect dialect() {
        return dialect;
    }

    public String name() {
        return name;
    }

    public DataSource dataSource() {
        return dataSource;
    }

    /** What is done in one transaction. */
    @FunctionalInterface
    public interface Work<T, X extends Exception> {
        T run() throws X;
    }

    /** Commits when the work returns and rolls back when it throws. Within a transaction the work becomes part of that. */
    public <T, X extends Exception> T inTransaction(Work<T, X> work) throws X {
        TransactionStatus transaction = transactionManager.getTransaction(null);
        T result;
        try {
            result = work.run();
        } catch (Throwable failure) {
            try {
                transactionManager.rollback(transaction);
            } catch (RuntimeException e) {
                failure.addSuppressed(e);
            }
            throw failure;
        }
        transactionManager.commit(transaction);
        return result;
    }

    @Override
    public void close() throws IOException {
        if (writer != null) {
            writer.close();
        }
        if (dataSource instanceof Closeable c) {
            c.close();
        }
    }

    // ---- value conventions -------------------------------------------------------------------------------------

    private static final ObjectReader STRINGS = Json.MAPPER.readerFor(new TypeReference<List<String>>() {});
    private static final ObjectReader STRING_MAP = Json.MAPPER.readerFor(new TypeReference<Map<String, String>>() {});

    public static Instant instant(Object v) {
        return switch (v) {
            case null -> null;
            case Instant i -> i;
            case OffsetDateTime o -> o.toInstant();
            case Timestamp t -> t.toLocalDateTime().toInstant(ZoneOffset.UTC);
            case LocalDateTime l -> l.toInstant(ZoneOffset.UTC);
            case java.util.Date d -> d.toInstant();
            case String s -> SqlTimes.parse(s);
            case byte[] b -> SqlTimes.parse(new String(b, java.nio.charset.StandardCharsets.UTF_8));
            default -> SqlTimes.parse(v.toString());
        };
    }

    /**
     * A time column of an embedded telemetry store. DuckDB's {@link Timestamp} passes through the time zone of the JVM and
     * loses the hour a clock change skips, so its times are read without one.
     */
    public static Instant storedInstant(ResultSet row, String column) throws SQLException {
        Object value = row.getObject(column);
        return instant(value instanceof Timestamp ? row.getObject(column, LocalDateTime.class) : value);
    }

    public static UUID uuid(Object v) {
        return switch (v) {
            case null -> null;
            case UUID u -> u;
            case String s -> s.isEmpty() ? null : UUID.fromString(s);
            case byte[] b -> b.length == 16 ? fromBytes(b) : UUID.fromString(new String(b, java.nio.charset.StandardCharsets.UTF_8));
            default -> UUID.fromString(v.toString());
        };
    }

    private static UUID fromBytes(byte[] b) {
        long hi = 0;
        long lo = 0;
        for (int i = 0; i < 8; i++) hi = (hi << 8) | (b[i] & 0xff);
        for (int i = 8; i < 16; i++) lo = (lo << 8) | (b[i] & 0xff);
        return new UUID(hi, lo);
    }

    /** NULL and "" are nil; "[]" is an empty slice. */
    public static List<String> stringList(String json) {
        if (json == null || json.isEmpty()) {
            return null;
        }
        try {
            return json.equals("[]") ? List.of() : STRINGS.readValue(json);
        } catch (JacksonException e) {
            throw new IllegalStateException("StringSlice.Scan: " + e.getMessage(), e);
        }
    }

    /** Nil and empty are "[]". */
    public static String stringListValue(List<String> list) {
        if (list == null || list.isEmpty()) {
            return "[]";
        }
        return ComparedJson.text(list);
    }

    public static Map<String, String> stringMap(String json) {
        if (json == null || json.isEmpty()) {
            return null;
        }
        try {
            return STRING_MAP.readValue(json);
        } catch (JacksonException e) {
            throw new IllegalStateException("map scan: " + e.getMessage(), e);
        }
    }
}
