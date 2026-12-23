package com.tracewayapp.traceway.db;

import com.fasterxml.jackson.core.type.TypeReference;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.RawJson;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.HandleCallback;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.argument.AbstractArgumentFactory;
import org.jdbi.v3.core.argument.Argument;
import org.jdbi.v3.core.config.ConfigRegistry;
import org.jdbi.v3.core.generic.GenericType;
import org.jdbi.v3.core.mapper.ColumnMapper;
import org.jdbi.v3.core.mapper.RowMapper;
import org.jdbi.v3.core.mapper.RowMapperFactory;
import org.jdbi.v3.core.mapper.reflect.ConstructorMapper;
import org.jdbi.v3.core.statement.StatementExceptions;

import javax.sql.DataSource;
import java.io.Closeable;
import java.io.IOException;
import java.lang.reflect.Type;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One SQL database (main or telemetry) behind JDBI, with the value conventions of the Go server's driver for its
 * dialect: how an {@link Instant}, a {@link UUID} and a JSON {@code []string} column ({@code models.StringSlice})
 * are written and read.
 *
 * <p>Records map from rows by constructor: {@code created_at} fills {@code createdAt}. Every record component must
 * have a column in the result.
 */
public final class Database implements Closeable {
    /** How an {@link Instant} argument is written to a text-typed time column. */
    public enum TimeText {
        /** {@code time.Time.String()}: what modernc.org/sqlite writes (main SQLite database). */
        GO_STRING,
        /** {@code 2006-01-02T15:04:05.000000000Z} (SQLite telemetry {@code SQLiteTime}). */
        FIXED_NANO,
        /** Native timestamp types (PostgreSQL, DuckDB). */
        NATIVE
    }

    private final Jdbi jdbi;
    private final Dialect dialect;
    private final DataSource dataSource;
    private final String name;

    public Database(String name, Dialect dialect, DataSource dataSource, TimeText timeText) {
        this.name = name;
        this.dialect = dialect;
        this.dataSource = dataSource;
        this.jdbi = Jdbi.create(dataSource);
        // The statement and its arguments stay out of messages, which reach responses and self-monitoring.
        jdbi.getConfig(StatementExceptions.class).setMessageRendering(StatementExceptions.MessageRendering.NONE);
        configure(jdbi, dialect, timeText);
    }

    public Jdbi jdbi() {
        return jdbi;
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

    /** {@code db.ExecuteTransaction}: commits when the callback returns, rolls back when it throws. */
    public <T, X extends Exception> T inTransaction(HandleCallback<T, X> callback) throws X {
        return jdbi.inTransaction(callback);
    }

    /** A handle outside any transaction (auto-commit), for telemetry reads and writes. */
    public <T, X extends Exception> T withHandle(HandleCallback<T, X> callback) throws X {
        return jdbi.withHandle(callback);
    }

    /** Opens a handle the caller must close. */
    public <X extends Exception> void useHandle(org.jdbi.v3.core.HandleConsumer<X> callback) throws X {
        jdbi.useHandle(callback);
    }

    public Handle open() {
        return jdbi.open();
    }

    @Override
    public void close() throws IOException {
        if (dataSource instanceof Closeable c) {
            c.close();
        }
    }

    // ---- value conventions -------------------------------------------------------------------------------------

    /** {@code List<String>} columns hold JSON text ({@code models.StringSlice}). */
    public static final GenericType<List<String>> STRING_LIST = new GenericType<>() {};

    private static void configure(Jdbi jdbi, Dialect dialect, TimeText timeText) {
        jdbi.registerArgument(new InstantArgumentFactory(dialect, timeText));
        jdbi.registerArgument(new UuidArgumentFactory(dialect));
        jdbi.registerColumnMapper(Instant.class, (rs, col, ctx) ->
                instant(dialect == Dialect.DUCKDB ? rs.getObject(col, LocalDateTime.class) : rs.getObject(col)));
        jdbi.registerColumnMapper(UUID.class, (rs, col, ctx) -> uuid(rs.getObject(col)));
        jdbi.registerColumnMapper(STRING_LIST, (ColumnMapper<List<String>>) (rs, col, ctx) -> stringList(rs.getString(col)));
        jdbi.registerColumnMapper(new GenericType<Map<String, String>>() {}, (rs, col, ctx) -> stringMap(rs.getString(col)));
        jdbi.registerArgument(new RawJsonArgumentFactory(dialect));
        jdbi.registerColumnMapper(RawJson.class, (rs, col, ctx) -> {
            String s = rs.getString(col);
            return s == null ? null : new RawJson(s);
        });
        jdbi.registerRowMapper(new RecordMapperFactory());
    }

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

    /** {@code models.StringSlice.Scan}: NULL and "" are nil; "[]" is an empty slice. */
    public static List<String> stringList(String json) {
        if (json == null || json.isEmpty()) {
            return null;
        }
        try {
            return GoJson.MAPPER.readValue(json, new TypeReference<List<String>>() {});
        } catch (IOException e) {
            throw new IllegalStateException("StringSlice.Scan: " + e.getMessage(), e);
        }
    }

    /** {@code models.StringSlice.Value}: nil and empty are "[]". */
    public static String stringListValue(List<String> list) {
        if (list == null || list.isEmpty()) {
            return "[]";
        }
        return GoJson.encodeString(list);
    }

    public static Map<String, String> stringMap(String json) {
        if (json == null || json.isEmpty()) {
            return null;
        }
        try {
            return GoJson.MAPPER.readValue(json, new TypeReference<Map<String, String>>() {});
        } catch (IOException e) {
            throw new IllegalStateException("map scan: " + e.getMessage(), e);
        }
    }

    private static final class InstantArgumentFactory extends AbstractArgumentFactory<Instant> {
        private final Dialect dialect;
        private final TimeText timeText;

        InstantArgumentFactory(Dialect dialect, TimeText timeText) {
            super(Types.VARCHAR);
            this.dialect = dialect;
            this.timeText = timeText;
        }

        @Override
        protected Argument build(Instant value, ConfigRegistry config) {
            return switch (timeText) {
                case GO_STRING -> (pos, st, ctx) -> st.setString(pos, SqlTimes.goString(value));
                case FIXED_NANO -> (pos, st, ctx) -> st.setString(pos, SqlTimes.fixedNano(value));
                case NATIVE -> dialect == Dialect.POSTGRES
                        ? (pos, st, ctx) -> st.setObject(pos, value.atOffset(ZoneOffset.UTC))
                        : (pos, st, ctx) -> st.setObject(pos, LocalDateTime.ofInstant(value, ZoneOffset.UTC));
            };
        }
    }

    private static final class UuidArgumentFactory extends AbstractArgumentFactory<UUID> {
        private final Dialect dialect;

        UuidArgumentFactory(Dialect dialect) {
            super(Types.VARCHAR);
            this.dialect = dialect;
        }

        @Override
        protected Argument build(UUID value, ConfigRegistry config) {
            if (dialect == Dialect.POSTGRES) {
                return (pos, st, ctx) -> st.setObject(pos, value);
            }
            return (pos, st, ctx) -> st.setString(pos, value.toString());
        }
    }

    /** Go binds JSON as bytes, which SQLite keeps as a BLOB; its {@code json.RawMessage} columns scan nothing else. */
    private static final class RawJsonArgumentFactory extends AbstractArgumentFactory<RawJson> {
        private final Dialect dialect;

        RawJsonArgumentFactory(Dialect dialect) {
            super(dialect == Dialect.SQLITE ? Types.BLOB : Types.VARCHAR);
            this.dialect = dialect;
        }

        @Override
        protected Argument build(RawJson raw, ConfigRegistry config) {
            RawJson value = raw.text().isEmpty() ? RawJson.EMPTY_OBJECT : raw;
            if (dialect == Dialect.SQLITE) {
                return (pos, st, ctx) -> st.setBytes(pos, value.bytes());
            }
            return (pos, st, ctx) -> st.setString(pos, value.text());
        }
    }

    /** Maps any record from a row through its canonical constructor. */
    private static final class RecordMapperFactory implements RowMapperFactory {
        private final Map<Class<?>, RowMapper<?>> cache = new ConcurrentHashMap<>();

        @Override
        public Optional<RowMapper<?>> build(Type type, ConfigRegistry config) {
            if (!(type instanceof Class<?> c) || !c.isRecord()) {
                return Optional.empty();
            }
            return Optional.of(cache.computeIfAbsent(c, k -> ConstructorMapper.of(k)));
        }
    }

    /** {@code db.IsUniqueViolation}. */
    public static boolean isUniqueViolation(Throwable err) {
        for (Throwable t = err; t != null; t = t.getCause()) {
            if (t instanceof SQLException se && "23505".equals(se.getSQLState())) {
                return true;
            }
            if (t.getMessage() != null && t.getMessage().contains("UNIQUE constraint failed")) {
                return true;
            }
        }
        return false;
    }
}
