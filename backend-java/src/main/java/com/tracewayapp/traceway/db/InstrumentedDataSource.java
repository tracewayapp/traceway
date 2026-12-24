package com.tracewayapp.traceway.db;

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
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import javax.sql.DataSource;

/**
 * A connection pool whose connections trace their statements ({@link StatementSpans}) and reword driver errors
 * ({@link DriverErrors}).
 */
public final class InstrumentedDataSource extends DelegatingDataSource implements AutoCloseable, java.io.Closeable {
    /** Connections of a pool right now. */
    record Usage(int inUse, int idle, int maxOpen) {}

    private final Supplier<Usage> usage;
    private final Runnable close;
    private final StatementSpans.Target target;
    private final Dialect dialect;
    private final AtomicLong waits = new AtomicLong();
    private final AtomicLong waitedNanos = new AtomicLong();

    InstrumentedDataSource(HikariDataSource pool, Dialect dialect, String namespace) {
        this(pool, () -> usage(pool), pool::close, dialect, namespace);
    }

    InstrumentedDataSource(PostgresPool pool, String namespace) {
        this(pool, pool::usage, pool::close, Dialect.POSTGRES, namespace);
    }

    private InstrumentedDataSource(DataSource pool, Supplier<Usage> usage, Runnable close, Dialect dialect, String namespace) {
        super(pool);
        this.usage = usage;
        this.close = close;
        this.dialect = dialect;
        this.target = new StatementSpans.Target(switch (dialect) {
            case SQLITE -> "sqlite";
            case POSTGRES -> "postgresql";
            case DUCKDB -> "duckdb";
            case CLICKHOUSE -> throw new IllegalArgumentException("ClickHouse has no JDBC pool");
        }, namespace);
    }

    /** {@code sql.DBStats}: connections now, and how often and how long callers waited for one since the start. */
    public record PoolStats(int open, int inUse, int idle, int maxOpen, long waits, long waitedNanos) {}

    public PoolStats stats() {
        Usage now = usage.get();
        return new PoolStats(now.inUse() + now.idle(), now.inUse(), now.idle(), now.maxOpen(), waits.get(), waitedNanos.get());
    }

    /** The bean is missing until the pool has opened its first connection. */
    private static Usage usage(HikariDataSource pool) {
        HikariPoolMXBean now = pool.getHikariPoolMXBean();
        return new Usage(now == null ? 0 : now.getActiveConnections(), now == null ? 0 : now.getIdleConnections(), pool.getMaximumPoolSize());
    }

    @Override
    public Connection getConnection() throws SQLException {
        Usage now = usage.get();
        boolean waits = now.inUse() >= now.maxOpen();
        long start = System.nanoTime();
        try {
            return proxy(Connection.class, new ConnectionHandler(inner.getConnection()));
        } catch (SQLException e) {
            throw DriverErrors.translate(e);
        } finally {
            if (waits) {
                this.waits.incrementAndGet();
                waitedNanos.addAndGet(System.nanoTime() - start);
            }
        }
    }

    @Override
    public void close() {
        close.run();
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

        ConnectionHandler(Connection connection) {
            this.connection = connection;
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
                case CallableStatement s -> proxy(CallableStatement.class, new StatementHandler(s, self, spans, sql(args)));
                case PreparedStatement s -> proxy(PreparedStatement.class, new StatementHandler(s, self, spans, sql(args)));
                case Statement s -> proxy(Statement.class, new StatementHandler(s, self, spans, null));
                case null, default -> result;
            };
        }

        private static boolean isPrepare(Method method) {
            return method.getName().startsWith("prepare");
        }

        private String sql(Object[] args) {
            return dialect == Dialect.POSTGRES ? numbered((String) args[0]) : (String) args[0];
        }

        /** SQLite and DuckDB compile a statement here, where Go's drivers do it as part of running it. */
        private Object prepare(Method method, Object[] args) throws Throwable {
            try {
                return call(connection, method, args);
            } catch (SQLException e) {
                spans.start(sql(args), 1).executed(e);
                throw e;
            }
        }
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

    private static final class StatementHandler implements InvocationHandler {
        private final Statement statement;
        private final Object connection;
        private final StatementSpans spans;
        private final String prepared;
        private int batched;
        private Reading reading;

        StatementHandler(Statement statement, Object connection, StatementSpans spans, String prepared) {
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
                case "close" -> finishReading(null);
                default -> { }
            }
            Object result = call(statement, method, args);
            return result instanceof ResultSet rows && name.equals("getResultSet") && reading != null
                    ? proxy(ResultSet.class, new RowsHandler(rows, reading)) : result;
        }

        private Object execute(String name, Method method, Object[] args) throws Throwable {
            finishReading(null);
            boolean batch = name.endsWith("Batch");
            String sql = args != null && args.length > 0 && args[0] instanceof String text ? text : prepared == null ? "" : prepared;
            int runs = batch ? Math.max(1, batched) : 1;
            if (batch) {
                batched = 0;
            }
            Execution execution = spans.start(sql, runs);
            Object result;
            try {
                result = call(statement, method, args);
            } catch (Throwable e) {
                execution.executed(e);
                throw e;
            }
            if (!execution.traced()) {
                return result;
            }
            // The first row is in; the rest of the result is read, and timed, until the rows are closed.
            if (result instanceof ResultSet rows) {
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
