package com.tracewayapp.traceway.db;

import org.postgresql.ds.PGPooledConnection;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.sql.Statement;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import javax.sql.ConnectionEvent;
import javax.sql.ConnectionEventListener;
import javax.sql.PooledConnection;

/**
 * Connections to PostgreSQL that behave as Go's {@code database/sql} during an outage: whoever needs a new connection opens it,
 * so a server that is away fails the request at once instead of holding it, and a session that died while it was idle is never
 * handed out, so one that restarted is not noticed.
 */
final class PostgresPool extends DelegatingDataSource implements AutoCloseable {
    private static final int CHECK_SECONDS = 5;
    private static final int WAIT_MINUTES = 10;

    private final int size;
    private final Semaphore free;
    private final ConcurrentLinkedDeque<PooledConnection> idle = new ConcurrentLinkedDeque<>();
    private volatile boolean closed;

    PostgresPool(PGSimpleDataSource server, int size) {
        super(server);
        this.size = size;
        this.free = new Semaphore(size, true);
    }

    @Override
    public Connection getConnection() throws SQLException {
        try {
            if (!free.tryAcquire(WAIT_MINUTES, TimeUnit.MINUTES)) {
                throw new SQLTransientConnectionException("no PostgreSQL connection became free in " + WAIT_MINUTES + " minutes");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SQLException("interrupted while waiting for a PostgreSQL connection", e);
        }
        try {
            Connection connection = idleConnection();
            return connection != null ? connection : lend(open());
        } catch (SQLException | RuntimeException e) {
            free.release();
            throw e;
        }
    }

    private Connection idleConnection() {
        for (PooledConnection candidate = idle.pollFirst(); candidate != null; candidate = idle.pollFirst()) {
            try {
                Connection connection = candidate.getConnection();
                if (connection.isValid(CHECK_SECONDS)) {
                    candidate.addConnectionEventListener(new Loan(candidate));
                    return connection;
                }
            } catch (SQLException e) {
                // It died while it was idle; the next one may live.
            }
            discard(candidate);
        }
        return null;
    }

    private PooledConnection open() throws SQLException {
        if (closed) {
            throw new SQLException("the PostgreSQL pool is closed");
        }
        PooledConnection opened = new PGPooledConnection(inner.getConnection(), true);
        try (Statement session = opened.getConnection().createStatement()) {
            session.execute("SET TIME ZONE 'UTC'");
            return opened;
        } catch (SQLException e) {
            discard(opened);
            throw e;
        }
    }

    private Connection lend(PooledConnection opened) throws SQLException {
        try {
            Connection connection = opened.getConnection();
            opened.addConnectionEventListener(new Loan(opened));
            return connection;
        } catch (SQLException e) {
            discard(opened);
            throw e;
        }
    }

    private static void discard(PooledConnection connection) {
        try {
            connection.close();
        } catch (SQLException e) {
            // It was of no use any more.
        }
    }

    /** One use of a connection, over when it is given back. */
    private final class Loan implements ConnectionEventListener {
        private final PooledConnection connection;
        private volatile boolean broken;

        Loan(PooledConnection connection) {
            this.connection = connection;
        }

        @Override
        public void connectionErrorOccurred(ConnectionEvent event) {
            broken = true;
        }

        @Override
        public void connectionClosed(ConnectionEvent event) {
            connection.removeConnectionEventListener(this);
            if (broken) {
                discard(connection);
            } else {
                idle.addFirst(connection);
            }
            free.release();
            if (closed) {
                discardIdle();
            }
        }
    }

    private void discardIdle() {
        for (PooledConnection connection = idle.pollFirst(); connection != null; connection = idle.pollFirst()) {
            discard(connection);
        }
    }

    InstrumentedDataSource.Usage usage() {
        return new InstrumentedDataSource.Usage(size - free.availablePermits(), idle.size(), size);
    }

    /** Connections in use end when they are given back. */
    @Override
    public void close() {
        closed = true;
        discardIdle();
    }
}
