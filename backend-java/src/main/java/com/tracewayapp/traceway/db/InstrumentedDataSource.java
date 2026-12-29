package com.tracewayapp.traceway.db;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.monitoring.StatementSpans;
import com.tracewayapp.traceway.monitoring.StatementSpans.Execution;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.duckdb.DuckDBConnection;
import org.jspecify.annotations.Nullable;
import org.sqlite.SQLiteConnection;

/**
 * A connection pool whose connections trace their statements ({@link StatementSpans}) and reword driver errors
 * ({@link DriverErrors}).
 */
public final class InstrumentedDataSource extends DelegatingDataSource implements AutoCloseable, java.io.Closeable {
    private static final Duration LONGEST_WAIT = Duration.ofMinutes(10);
    /** SQL states of a pooled connection that turned out to be dead, which says nothing about connecting again. */
    static final Set<String> CONNECTION_DIED = Set.of("08003", "08006", "57P01");

    private final HikariDataSource pool;
    private final Runnable connectionDied;
    private final StatementSpans.Target target;
    private final Dialect dialect;
    /** The driver's connection, for a driver whose statements are kept here; null for PostgreSQL, whose driver keeps them. */
    private final @Nullable Class<? extends Connection> keptBy;
    private final Map<Connection, StatementCache> statements = new ConcurrentHashMap<>();
    private final AtomicLong waits = new AtomicLong();
    private final AtomicLong waitedNanos = new AtomicLong();

    InstrumentedDataSource(HikariDataSource pool, Dialect dialect, String namespace) {
        this(pool, dialect, namespace, () -> {});
    }

    /** @param connectionDied is run when a statement finds its connection dead */
    InstrumentedDataSource(HikariDataSource pool, Dialect dialect, String namespace, Runnable connectionDied) {
        super(pool);
        this.pool = pool;
        this.connectionDied = connectionDied;
        this.dialect = dialect;
        this.keptBy = switch (dialect) {
            case SQLITE -> SQLiteConnection.class;
            case DUCKDB -> DuckDBConnection.class;
            case POSTGRES, CLICKHOUSE -> null;
        };
        this.target = new StatementSpans.Target(switch (dialect) {
            case SQLITE -> "sqlite";
            case POSTGRES -> "postgresql";
            case DUCKDB -> "duckdb";
            case CLICKHOUSE -> throw new IllegalArgumentException("ClickHouse has no JDBC pool");
        }, namespace);
    }

    /** Connections now, and how often and how long callers waited for one since the start. */
    public record PoolStats(int open, int inUse, int idle, int maxOpen, long waits, long waitedNanos) {}

    public PoolStats stats() {
        HikariPoolMXBean now = pool.getHikariPoolMXBean();
        return now == null ? new PoolStats(0, 0, 0, pool.getMaximumPoolSize(), 0, 0)
                : new PoolStats(now.getTotalConnections(), now.getActiveConnections(), now.getIdleConnections(),
                        pool.getMaximumPoolSize(), waits.get(), waitedNanos.get());
    }

    @Override
    public Connection getConnection() throws SQLException {
        HikariPoolMXBean now = pool.getHikariPoolMXBean();
        boolean waits = now != null && now.getActiveConnections() >= pool.getMaximumPoolSize();
        long start = System.nanoTime();
        try {
            return proxy(Connection.class, new ConnectionHandler(borrow()));
        } catch (SQLException e) {
            throw DriverErrors.translate(e);
        } finally {
            if (waits) {
                this.waits.incrementAndGet();
                waitedNanos.addAndGet(System.nanoTime() - start);
            }
        }
    }

    /**
     * Waits as long as every connection is in use, like {@code database/sql}, and fails once the server refuses new ones:
     * Hikari's timeout carries the last failure of a connection, and none when the pool was only busy. The failure may be
     * from before the server came back, so it counts when the next attempt is refused as well.
     */
    private Connection borrow() throws SQLException {
        long deadline = System.nanoTime() + LONGEST_WAIT.toNanos();
        boolean refusedBefore = false;
        while (true) {
            try {
                return pool.getConnection();
            } catch (SQLTransientConnectionException e) {
                if (e.getCause() instanceof SQLException refused && !CONNECTION_DIED.contains(String.valueOf(refused.getSQLState()))) {
                    if (refusedBefore) {
                        throw refused;
                    }
                    refusedBefore = true;
                } else {
                    refusedBefore = false;
                }
                if (pool.isClosed() || System.nanoTime() - deadline >= 0) {
                    throw e;
                }
            }
        }
    }

    @Override
    public void close() {
        for (StatementCache cache : statements.values()) {
            try {
                cache.close();
            } catch (SQLException e) {
                Log.error("cannot close the prepared statements of a connection", e);
            }
        }
        pool.close();
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(InstrumentedDataSource.class.getClassLoader(), new Class<?>[] {type}, handler));
    }

    private static Object call(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause() instanceof SQLException sql ? DriverErrors.translate(sql) : e.getCause();
        }
    }

    private final class ConnectionHandler implements InvocationHandler {
        private final Connection connection;
        private final StatementSpans spans = new StatementSpans(target);

        private final StatementCache cache;

        ConnectionHandler(Connection connection) throws SQLException {
            this.connection = connection;
            this.cache = keptBy == null ? null : statements.computeIfAbsent(connection.unwrap(keptBy), StatementCache::new);
        }

        @Override
        public Object invoke(Object self, Method method, Object[] args) throws Throwable {
            switch (method.getName()) {
                case "commit", "rollback", "close" -> {
                    if (args == null) {
                        spans.endTransaction();
                    }
                }
                case "setAutoCommit" -> {
                    if ((boolean) args[0]) {
                        spans.endTransaction();
                    }
                }
                default -> { }
            }
            Object result = isPrepare(method) ? prepare(method, args) : call(connection, method, args);
            if (method.getName().equals("setAutoCommit") && !(boolean) args[0]) {
                spans.beginTransaction();
            }
            return switch (result) {
                case CallableStatement s -> proxy(CallableStatement.class,
                        new StatementHandler(s, self, spans, (String) args[0], null));
                case PreparedStatement s -> proxy(PreparedStatement.class,
                        new StatementHandler(s, self, spans, (String) args[0], cached(args) ? cache : null));
                case Statement s -> proxy(Statement.class, new StatementHandler(s, self, spans, null, null));
                case null, default -> result;
            };
        }

        private static boolean isPrepare(Method method) {
            return method.getName().startsWith("prepare");
        }

        /** Statements that return generated keys are the driver's to finish. */
        private boolean cached(Object[] args) {
            return cache != null && args.length == 1;
        }

        /** SQLite and DuckDB compile a statement here, where Go's drivers do it as part of running it. */
        private Object prepare(Method method, Object[] args) throws Throwable {
            try {
                return cached(args) ? cache.take((String) args[0]) : call(connection, method, args);
            } catch (SQLException e) {
                if (cached(args)) {
                    e = DriverErrors.translate(e);
                }
                spans.start(reported((String) args[0]), 1).executed(e);
                throw e;
            }
        }
    }

    /** A prepared statement as a monitoring project is told about it. */
    private String reported(String prepared) {
        return dialect == Dialect.POSTGRES ? numbered(prepared) : prepared;
    }

    /** The placeholders of a PostgreSQL statement as the server sees them: {@code ?} becomes {@code $1}. */
    static String numbered(String sql) {
        if (sql.indexOf('?') < 0) {
            return sql;
        }
        StringBuilder text = new StringBuilder(sql.length() + 16);
        char quote = 0;
        int n = 0;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (quote != 0) {
                quote = c == quote ? 0 : quote;
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '?') {
                if (i + 1 < sql.length() && sql.charAt(i + 1) == '?') {
                    i++;
                } else {
                    text.append('$').append(++n);
                    continue;
                }
            }
            text.append(c);
        }
        return text.toString();
    }

    private final class StatementHandler implements InvocationHandler {
        private final Statement statement;
        private final Object connection;
        private final StatementSpans spans;
        private final String prepared;
        /** Where the statement goes when it is closed; null when it is closed for good. */
        private StatementCache cache;
        private boolean closed;
        private ResultSet rows;
        /** Whether the last run has rows that nobody has asked for. */
        private boolean unread;
        private int batched;
        private Reading reading;

        StatementHandler(Statement statement, Object connection, StatementSpans spans, String prepared, StatementCache cache) {
            this.cache = cache;
            this.statement = statement;
            this.connection = connection;
            this.spans = spans;
            this.prepared = prepared;
        }

        @Override
        public Object invoke(Object self, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if (name.startsWith("execute")) {
                return execute(name, method, args);
            }
            switch (name) {
                case "getConnection" -> {
                    return connection;
                }
                case "addBatch" -> batched++;
                case "clearBatch" -> batched = 0;
                case "close" -> {
                    finishReading(null);
                    if (closed) {
                        return null;
                    }
                    closed = true;
                    if (cache != null) {
                        giveBack();
                        return null;
                    }
                }
                case "isClosed" -> {
                    return closed || statement.isClosed();
                }
                // They would apply to whoever uses the statement next.
                case "setQueryTimeout", "setMaxRows", "setLargeMaxRows", "setFetchSize", "setFetchDirection", "setMaxFieldSize",
                        "setEscapeProcessing", "setCursorName", "setPoolable", "closeOnCompletion", "cancel" -> cache = null;
                default -> { }
            }
            Object result = call(statement, method, args);
            if (!name.equals("getResultSet") || !(result instanceof ResultSet opened)) {
                return result;
            }
            rows = opened;
            return reading == null ? opened : proxy(ResultSet.class, new RowsHandler(opened, reading));
        }

        /** Rows left open would keep the connection at the state the database had, and its next write would fail. */
        private void giveBack() throws SQLException {
            try {
                if (rows == null && unread) {
                    rows = statement.getResultSet();
                }
                if (rows != null) {
                    rows.close();
                }
                cache.giveBack(prepared, (PreparedStatement) statement);
            } catch (SQLException e) {
                statement.close();
                throw DriverErrors.translate(e);
            }
        }

        private Object execute(String name, Method method, Object[] args) throws Throwable {
            finishReading(null);
            boolean batch = name.endsWith("Batch");
            String own = args != null && args.length > 0 && args[0] instanceof String text ? text : prepared == null ? "" : null;
            int runs = batch ? Math.max(1, batched) : 1;
            if (batch) {
                batched = 0;
            }
            Execution execution = spans.isTraced() ? spans.start(own == null ? reported(prepared) : own, runs)
                    : StatementSpans.UNTRACED;
            Object result;
            try {
                result = call(statement, method, args);
            } catch (Throwable e) {
                cache = null;
                if (e instanceof SQLException error && CONNECTION_DIED.contains(String.valueOf(error.getSQLState()))) {
                    connectionDied.run();
                }
                execution.executed(e);
                throw e;
            }
            rows = result instanceof ResultSet opened ? opened : null;
            unread = Boolean.TRUE.equals(result);
            if (!execution.traced()) {
                return result;
            }
            // The first row is in; the rest of the result is read, and timed, until the rows are closed.
            if (rows != null) {
                reading = new Reading(execution);
                return proxy(ResultSet.class, new RowsHandler(rows, reading));
            }
            if (Boolean.TRUE.equals(result)) {
                reading = new Reading(execution);
            } else {
                execution.executed(null);
            }
            return result;
        }

        private void finishReading(Throwable error) {
            if (reading != null) {
                reading.finish(error);
                reading = null;
            }
        }
    }

    private static final class Reading {
        private final Execution execution;
        private Throwable failure;
        private boolean finished;

        Reading(Execution execution) {
            this.execution = execution;
            execution.opened();
        }

        void finish(Throwable error) {
            if (!finished) {
                finished = true;
                execution.closed(failure == null ? error : failure);
            }
        }
    }

    private record RowsHandler(ResultSet rows, Reading reading) implements InvocationHandler {
        @Override
        public Object invoke(Object self, Method method, Object[] args) throws Throwable {
            try {
                Object result = call(rows, method, args);
                if (method.getName().equals("close") || method.getName().equals("next") && !(boolean) result) {
                    reading.finish(null);
                }
                return result;
            } catch (SQLException e) {
                if (method.getName().equals("next")) {
                    reading.failure = e;
                }
                throw e;
            }
        }
    }
}
