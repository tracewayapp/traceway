package com.tracewayapp.traceway.db.clickhouse;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.StandardSocketOptions;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

/** The connections to the server that are kept between requests, which each take one of them. */
public final class ServerConnections {
    /** After a rest of this long a connection is asked whether it is still open, even for a request that can be sent again. */
    private static final long CHECKED_AFTER = TimeUnit.MILLISECONDS.toNanos(50);

    /** A request may take this much longer than it should. */
    private static final Duration PRECISION = Duration.ofMillis(50);

    /**
     * When each request under way has to be over, by {@link System#nanoTime}. One thread looks after all of them: a timer for
     * every wait costs more than the wait itself.
     */
    private static final Map<ServerConnection, Long> DEADLINES = new ConcurrentHashMap<>();

    static {
        Thread.ofPlatform().daemon().name("clickhouse-deadlines").start(ServerConnections::endLateRequests);
    }

    private final String host;
    private final int port;
    /** Null for a server without TLS. */
    private final SSLContext tls;
    private final int connectMillis;
    /** The one used last is taken first, so those that a quiet server does not need grow old at the other end. */
    private final ConcurrentLinkedDeque<ServerConnection> idle = new ConcurrentLinkedDeque<>();

    /** @param tls for an address with https, else null */
    public ServerConnections(URI address, SSLContext tls, Duration connectTimeout) {
        // Not getHost, which knows no name with an underscore, as containers have them.
        String authority = address.getRawAuthority();
        int colon = authority.lastIndexOf(':');
        boolean namesPort = colon > authority.lastIndexOf(']') && colon < authority.length() - 1;
        this.host = colon > authority.lastIndexOf(']') ? authority.substring(0, colon) : authority;
        this.port = namesPort ? Integer.parseInt(authority.substring(colon + 1)) : tls == null ? 80 : 443;
        this.tls = tls;
        this.connectMillis = (int) connectTimeout.toMillis();
    }

    private static void endLateRequests() {
        while (true) {
            LockSupport.parkNanos(PRECISION.toNanos());
            long now = System.nanoTime();
            DEADLINES.forEach((connection, deadline) -> {
                // Only when the request has not been answered meanwhile.
                if (deadline - now <= 0 && DEADLINES.remove(connection, deadline)) {
                    connection.giveUp();
                }
            });
        }
    }

    /** The answer was read, or nobody wants the rest of it. */
    private void release(ServerConnection connection, boolean isReusable) {
        boolean isInTime = DEADLINES.remove(connection) != null;
        if (isReusable && isInTime) {
            idle.addFirst(connection);
        } else {
            connection.close();
        }
    }

    /** For the head of a request. */
    public String host() {
        return port == (tls == null ? 80 : 443) ? host : host + ":" + port;
    }

    /**
     * Sends a request and waits for the start of its answer.
     *
     * @param head everything before the number of bytes in the body, which the {@code Content-Length} at its end names
     * @param deadline when it has to be answered, by {@link System#nanoTime}
     * @param isRepeatable whether the caller sends it again when the server had closed the connection meanwhile
     * @throws ConnectException when nothing was sent
     */
    public ServerAnswer request(byte[] head, byte[] body, int size, long deadline, boolean isRepeatable) throws IOException {
        ServerConnection connection = take(isRepeatable ? CHECKED_AFTER : 0);
        DEADLINES.put(connection, deadline);
        try {
            connection.send(head, body, size);
            return new ServerAnswer(connection, this::release);
        } catch (IOException e) {
            DEADLINES.remove(connection);
            connection.close();
            if (!(e instanceof SocketTimeoutException) && !Thread.currentThread().isInterrupted()) {
                // A server that restarted closed the others as well.
                for (ServerConnection other = idle.pollFirst(); other != null; other = idle.pollFirst()) {
                    other.close();
                }
            }
            throw e;
        }
    }

    private ServerConnection take(long checkedAfter) throws IOException {
        long now = System.nanoTime();
        for (ServerConnection next = idle.pollFirst(); next != null; next = idle.pollFirst()) {
            if (next.isExpired(now)) {
                next.close();
                // Those behind it rested for even longer.
                closeExpired(now);
            } else if (next.isAlive(now, checkedAfter)) {
                return next;
            } else {
                next.close();
            }
        }
        return open();
    }

    private void closeExpired(long now) {
        for (ServerConnection last = idle.pollLast(); last != null; last = idle.pollLast()) {
            if (!last.isExpired(now)) {
                idle.addLast(last);
                return;
            }
            last.close();
        }
    }

    private ServerConnection open() throws IOException {
        InetSocketAddress address = new InetSocketAddress(host, port);
        if (address.isUnresolved()) {
            throw connectFailure(new UnknownHostException(host));
        }
        SocketChannel channel = SocketChannel.open();
        boolean opened = false;
        try {
            channel.setOption(StandardSocketOptions.TCP_NODELAY, true);
            Socket socket = channel.socket();
            try {
                socket.connect(address, connectMillis);
            } catch (SocketTimeoutException e) {
                throw connectFailure(e);
            }
            ServerConnection connection = new ServerConnection(channel, tls == null ? socket : secured(socket));
            opened = true;
            return connection;
        } finally {
            if (!opened) {
                channel.close();
            }
        }
    }

    private static ConnectException connectFailure(IOException cause) {
        ConnectException failure = new ConnectException(cause.getMessage());
        failure.initCause(cause);
        return failure;
    }

    private SSLSocket secured(Socket socket) throws IOException {
        socket.setSoTimeout(connectMillis);
        SSLSocket secured = (SSLSocket) tls.getSocketFactory().createSocket(socket, host, port, true);
        SSLParameters parameters = secured.getSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        secured.setSSLParameters(parameters);
        secured.startHandshake();
        return secured;
    }
}
