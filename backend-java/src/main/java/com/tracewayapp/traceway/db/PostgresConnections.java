package com.tracewayapp.traceway.db;

import com.tracewayapp.traceway.config.DatabaseSettings;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.SocketFactory;
import org.postgresql.jdbc.PgConnection;
import org.postgresql.util.HostSpec;
import org.springframework.jdbc.datasource.AbstractDataSource;

/**
 * Opens connections to PostgreSQL that know whether the server has closed them without asking it. The pool wants to know that
 * each time it lends one out, since the first statement after a restart of the server would fail, and a question to the server
 * takes as long as the statement itself. Asking is still the only way to notice a connection that something in between dropped,
 * so that is done for a transaction, for a connection that rested and after a statement found another one dead.
 */
final class PostgresConnections extends AbstractDataSource {
    /** How long connecting may take in all. */
    private static final Duration LONGEST_LOGIN = Duration.ofSeconds(60);
    /** How long a connection that answered is taken to work. */
    private static final Duration TRUSTED = Duration.ofMillis(500);
    /** Bound while a connection for a transaction is taken from the pool. */
    private static final ScopedValue<Boolean> IN_TRANSACTION = ScopedValue.newInstance();

    private final String url;
    private final HostSpec host;
    private final Properties settings;
    /** Connections that answered before this, by {@link System#nanoTime}, are asked again. */
    private volatile long doubted = System.nanoTime();

    PostgresConnections(DatabaseSettings.Postgres server, Properties settings) {
        this.url = "jdbc:postgresql://" + server.host() + ":" + server.port() + "/" + server.database();
        this.host = new HostSpec(server.host(), Integer.parseInt(server.port()));
        this.settings = settings;
        settings.setProperty("PGHOST", server.host());
        settings.setProperty("PGPORT", server.port());
        settings.setProperty("PGDBNAME", server.database());
        settings.setProperty("user", server.username());
        settings.setProperty("password", server.password());
        settings.setProperty("socketFactory", Sockets.class.getName());
    }

    /** One of the connections turned out to be dead, and what ended it may have ended the others too. */
    void doubt() {
        doubted = System.nanoTime();
    }

    /** Takes a connection whose first statement cannot be sent again on another one. */
    static void forTransaction(Runnable begin) {
        ScopedValue.where(IN_TRANSACTION, true).run(begin);
    }

    @Override
    public Connection getConnection() throws SQLException {
        String attempt = UUID.randomUUID().toString();
        Properties own = new Properties();
        own.putAll(settings);
        own.setProperty("socketFactoryArg", attempt);
        FutureTask<Connection> login = new FutureTask<>(() -> {
            try {
                return new LiveConnection(host, own, url, attempt);
            } finally {
                Sockets.OF_ATTEMPT.remove(attempt);
            }
        });
        Thread.ofVirtual().name("postgres-login").start(login);
        try {
            return login.get(LONGEST_LOGIN.toNanos(), TimeUnit.NANOSECONDS);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof SQLException refused ? refused : new SQLException(e.getCause());
        } catch (TimeoutException e) {
            login.cancel(true);
            throw new SQLException("Connection attempt timed out.", "08001", e);
        } catch (InterruptedException e) {
            login.cancel(true);
            Thread.currentThread().interrupt();
            throw new SQLException("interrupted while connecting", "08001", e);
        }
    }

    @Override
    public Connection getConnection(String username, String password) {
        throw new UnsupportedOperationException("the user is that of the settings");
    }

    @Override
    public void setLoginTimeout(int seconds) {
        // The pool would set how long a caller waits for a connection, which is not how long connecting may take.
    }

    private final class LiveConnection extends PgConnection {
        private final SocketChannel socket;
        private final ByteBuffer unexpected = ByteBuffer.allocate(1);
        private long asked = System.nanoTime();

        LiveConnection(HostSpec host, Properties settings, String url, String attempt) throws SQLException {
            super(new HostSpec[] {host}, settings, url);
            this.socket = Sockets.OF_ATTEMPT.get(attempt).last;
        }

        /** Called before a connection is lent out, by one thread at a time. */
        @Override
        public boolean isValid(int timeout) throws SQLException {
            long now = System.nanoTime();
            boolean isTrusted = now - asked < TRUSTED.toNanos() && asked - doubted > 0 && !IN_TRANSACTION.isBound();
            if (!isTrusted || !isSilent()) {
                if (!super.isValid(timeout)) {
                    return false;
                }
            }
            asked = now;
            return true;
        }

        /** Whether the server has neither closed the connection nor said why it is about to. */
        private boolean isSilent() {
            try {
                if (socket.socket().getInputStream().available() > 0) {
                    return false;
                }
                socket.configureBlocking(false);
                try {
                    // The connection is of no more use when there is something to read after all.
                    if (socket.read(unexpected.clear()) != 0) {
                        socket.close();
                    }
                } finally {
                    if (socket.isOpen()) {
                        socket.configureBlocking(true);
                    }
                }
                return socket.isOpen();
            } catch (IOException e) {
                return false;
            }
        }
    }

    /** Gives the driver sockets that can be read without waiting. The driver makes one of these for each connection. */
    public static final class Sockets extends SocketFactory {
        private static final Map<String, Sockets> OF_ATTEMPT = new ConcurrentHashMap<>();

        /** The driver connects a second time when the server does not want the encryption it asked for. */
        private volatile SocketChannel last;

        /** The signature the driver looks for. */
        public Sockets(String attempt) {
            OF_ATTEMPT.put(attempt, this);
        }

        @Override
        public Socket createSocket() {
            try {
                last = SocketChannel.open();
                return last.socket();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            return connected(new InetSocketAddress(host, port), null);
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return connected(new InetSocketAddress(host, port), null);
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress local, int localPort) throws IOException {
            return connected(new InetSocketAddress(host, port), new InetSocketAddress(local, localPort));
        }

        @Override
        public Socket createSocket(InetAddress host, int port, InetAddress local, int localPort) throws IOException {
            return connected(new InetSocketAddress(host, port), new InetSocketAddress(local, localPort));
        }

        private Socket connected(InetSocketAddress server, InetSocketAddress local) throws IOException {
            Socket socket = createSocket();
            socket.bind(local);
            socket.connect(server);
            return socket;
        }
    }
}
