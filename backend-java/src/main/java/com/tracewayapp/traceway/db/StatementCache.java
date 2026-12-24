package com.tracewayapp.traceway.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.LinkedHashMap;

/**
 * The statements one SQLite connection compiled and nobody is using: compiling takes longer than running a small query, and
 * the driver keeps none. The PostgreSQL driver has its own cache. DuckDB must not have one: it plans with the statistics the
 * table has at that moment, and a plan used again after more rows arrived can leave them out.
 */
final class StatementCache implements AutoCloseable {
    private static final int LIMIT = 64;

    private final Connection connection;
    private final LinkedHashMap<String, PreparedStatement> idle = new LinkedHashMap<>(16, 0.75f, true);
    private boolean closed;

    /** @param connection the driver's own connection, not the pool's wrapper, which closes its statements with it */
    StatementCache(Connection connection) {
        this.connection = connection;
    }

    /** A statement nobody else uses until it is given back; two readers of one text at a time each get their own. */
    PreparedStatement take(String sql) throws SQLException {
        PreparedStatement statement;
        synchronized (this) {
            statement = idle.remove(sql);
        }
        return statement != null ? statement : connection.prepareStatement(sql);
    }

    /** Takes back a statement whose rows are closed. */
    void giveBack(String sql, PreparedStatement statement) throws SQLException {
        statement.clearParameters();
        PreparedStatement surplus;
        synchronized (this) {
            if (closed) {
                surplus = statement;
            } else {
                surplus = idle.put(sql, statement);
                if (surplus == null && idle.size() > LIMIT) {
                    surplus = idle.pollFirstEntry().getValue();
                }
            }
        }
        if (surplus != null) {
            surplus.close();
        }
    }

    @Override
    public synchronized void close() throws SQLException {
        closed = true;
        for (PreparedStatement statement : idle.values()) {
            statement.close();
        }
        idle.clear();
    }
}
