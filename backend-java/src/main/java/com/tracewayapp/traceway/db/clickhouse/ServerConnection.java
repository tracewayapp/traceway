package com.tracewayapp.traceway.db.clickhouse;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * One connection to the server, for one request at a time. The thread of a request writes it and reads the answer itself:
 * handing both to threads of a client costs more than most statements do.
 *
 * <p>Interrupting that thread closes the connection, which ends the statement in ClickHouse.
 */
final class ServerConnection implements Closeable {
    /** A request up to this size is one write. */
    private static final int WRITTEN_AT_ONCE = 16 << 10;
    private static final int LONGEST_LINE = 16 << 10;

    private final SocketChannel channel;
    private final InputStream in;
    private final OutputStream out;
    private final byte[] outgoing = new byte[WRITTEN_AT_ONCE];
    /** What arrived and was not read yet is from {@code at} to {@code end}. */
    private final byte[] incoming = new byte[LONGEST_LINE];
    private int at;
    private int end;
    /** Set by whoever watches over the requests. */
    private volatile boolean late;
    /** When the server may close the connection. */
    private long usableUntil;
    private long idleSince;

    ServerConnection(SocketChannel channel, Socket socket) throws IOException {
        this.channel = channel;
        this.in = socket.getInputStream();
        this.out = socket.getOutputStream();
    }

    /** @param head the lines of the request up to the number of the bytes of {@code body} */
    void send(byte[] head, byte[] body, int size) throws IOException {
        byte[] length = (size + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        int written = head.length + length.length;
        byte[] start = written <= outgoing.length ? outgoing : new byte[written];
        System.arraycopy(head, 0, start, 0, head.length);
        System.arraycopy(length, 0, start, head.length, length.length);
        try {
            if (written + size <= outgoing.length) {
                System.arraycopy(body, 0, outgoing, written, size);
                out.write(outgoing, 0, written + size);
            } else {
                out.write(start, 0, written);
                out.write(body, 0, size);
            }
        } catch (IOException e) {
            throw late ? timedOut() : e;
        }
    }

    private static SocketTimeoutException timedOut() {
        return new SocketTimeoutException("request timed out");
    }

    /** Ends the request, whose thread waits for the server. */
    void giveUp() {
        late = true;
        close();
    }

    private boolean fill() throws IOException {
        at = 0;
        end = Math.max(receive(incoming, 0, incoming.length), 0);
        return end > 0;
    }

    private int receive(byte[] into, int from, int size) throws IOException {
        try {
            return in.read(into, from, size);
        } catch (IOException e) {
            throw late ? timedOut() : e;
        }
    }

    /** Bytes of the answer, or -1 when the server closed the connection. */
    int read(byte[] into, int from, int size) throws IOException {
        if (at == end) {
            // What is asked for need not go through the buffer.
            if (size >= incoming.length) {
                return receive(into, from, size);
            }
            if (!fill()) {
                return -1;
            }
        }
        int part = Math.min(size, end - at);
        System.arraycopy(incoming, at, into, from, part);
        at += part;
        return part;
    }

    /** The next line of the answer without its end. */
    String line() throws IOException {
        StringBuilder start = null;
        while (true) {
            if (at == end && !fill()) {
                throw new EOFException("the server closed the connection");
            }
            int stop = at;
            while (stop < end && incoming[stop] != '\n') {
                stop++;
            }
            String part = new String(incoming, at, stop - at, StandardCharsets.ISO_8859_1);
            boolean isWhole = stop < end;
            at = isWhole ? stop + 1 : end;
            if (isWhole && start == null) {
                return part.endsWith("\r") ? part.substring(0, part.length() - 1) : part;
            }
            start = (start == null ? new StringBuilder() : start).append(part);
            if (start.length() > LONGEST_LINE) {
                throw new IOException("a line of the answer has more than " + LONGEST_LINE + " bytes");
            }
            if (isWhole) {
                int length = start.length();
                return start.substring(0, length > 0 && start.charAt(length - 1) == '\r' ? length - 1 : length);
            }
        }
    }

    /** Whether everything that arrived was read. */
    boolean isDrained() {
        return at == end;
    }

    /** Ready for another request within the next {@code nanos}. */
    void rest(long nanos) {
        idleSince = System.nanoTime();
        usableUntil = idleSince + nanos;
    }

    boolean isExpired(long now) {
        return usableUntil - now <= 0;
    }

    /** Whether the server has not closed the connection, as far as is known when it rested for less than {@code restedNanos}. */
    boolean isAlive(long now, long restedNanos) {
        if (now - idleSince < restedNanos) {
            return true;
        }
        try {
            channel.configureBlocking(false);
            int read = channel.read(ByteBuffer.wrap(outgoing, 0, 1));
            channel.configureBlocking(true);
            return read == 0;
        } catch (IOException e) {
            return false;
        }
    }

    @Override
    public void close() {
        try {
            channel.close();
        } catch (IOException e) {
            // It is given up either way.
        }
    }
}
