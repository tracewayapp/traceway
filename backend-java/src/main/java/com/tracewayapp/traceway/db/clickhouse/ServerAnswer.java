package com.tracewayapp.traceway.db.clickhouse;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/**
 * An answer of the server. Its connection is ready for the next request once the body was read or closed.
 */
public final class ServerAnswer extends InputStream {
    /** What is left of an answer is read rather than its connection given up, unless it is more than this. */
    private static final int WORTH_READING = 64 << 10;
    /** For a server that does not say how long it keeps an idle connection. */
    private static final long KEPT_SECONDS = 30;

    /** Takes back the connection of an answer. */
    @FunctionalInterface
    interface Release {
        void accept(ServerConnection connection, boolean isReusable);
    }

    private final ServerConnection connection;
    private final Release release;
    private int status;
    private String exceptionCode = "";
    private String encoding = "";
    private boolean chunked;
    private boolean closes;
    private long keptSeconds = KEPT_SECONDS;
    /** Bytes left of the body, or of its current chunk; -1 for a body that ends with the connection. */
    private long left = -1;
    private boolean done;

    ServerAnswer(ServerConnection connection, Release release) throws IOException {
        this.connection = connection;
        this.release = release;
        do {
            readHead();
        } while (status / 100 == 1);
        if (chunked) {
            left = 0;
        } else if (left == 0 || status == 204 || status == 304) {
            finish(true);
        }
    }

    private void readHead() throws IOException {
        String first = connection.line();
        // HTTP/1.1 200 OK
        if (!first.startsWith("HTTP/1.") || first.length() < 12) {
            throw new IOException("not an HTTP answer");
        }
        status = number(first.substring(9, 12));
        closes = first.charAt(7) == '0';
        for (String line = connection.line(); !line.isEmpty(); line = connection.line()) {
            int colon = line.indexOf(':');
            if (colon < 0) {
                throw new IOException("a header without a value");
            }
            header(line, colon);
        }
    }

    private void header(String line, int colon) throws IOException {
        // The length tells most of those nobody asks for apart.
        switch (colon) {
            case 10 -> {
                if (is(line, "Connection") || is(line, "Keep-Alive")) {
                    connectionHeader(line, line.substring(colon + 1).trim());
                }
            }
            case 14 -> {
                if (is(line, "Content-Length")) {
                    left = length(line.substring(colon + 1).trim(), 10);
                }
            }
            case 16 -> {
                if (is(line, "Content-Encoding")) {
                    encoding = line.substring(colon + 1).trim();
                }
            }
            case 17 -> {
                if (is(line, "Transfer-Encoding")) {
                    chunked = line.regionMatches(true, line.length() - 7, "chunked", 0, 7);
                }
            }
            case 27 -> {
                if (is(line, "X-ClickHouse-Exception-Code")) {
                    exceptionCode = line.substring(colon + 1).trim();
                }
            }
            default -> { }
        }
    }

    private static boolean is(String line, String header) {
        return line.regionMatches(true, 0, header, 0, header.length());
    }

    private void connectionHeader(String line, String value) {
        if (is(line, "Connection")) {
            closes = value.equalsIgnoreCase("close") || closes && !value.equalsIgnoreCase("keep-alive");
            return;
        }
        int timeout = value.indexOf("timeout=");
        if (timeout >= 0) {
            int digit = timeout + "timeout=".length();
            long seconds = 0;
            for (; digit < value.length() && Character.isDigit(value.charAt(digit)) && seconds < KEPT_SECONDS; digit++) {
                seconds = seconds * 10 + Character.digit(value.charAt(digit), 10);
            }
            keptSeconds = Math.min(seconds, KEPT_SECONDS);
        }
    }

    private static int number(String text) throws IOException {
        return (int) length(text, 10);
    }

    private static long length(String text, int radix) throws IOException {
        try {
            long length = Long.parseLong(text, radix);
            if (length >= 0) {
                return length;
            }
        } catch (NumberFormatException e) {
            // Refused below.
        }
        throw new IOException("\"" + text + "\" is no number in an HTTP answer");
    }

    public int status() {
        return status;
    }

    /** ClickHouse's code of what went wrong, {@code ""} when it does not say. */
    public String exceptionCode() {
        return exceptionCode;
    }

    public String encoding() {
        return encoding;
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] into, int from, int size) throws IOException {
        if (size == 0) {
            return 0;
        }
        if (done || left == 0 && !nextChunk()) {
            return -1;
        }
        int read = connection.read(into, from, left < 0 ? size : (int) Math.min(size, left));
        if (read < 0) {
            finish(false);
            if (left < 0) {
                return -1;
            }
            throw new EOFException("the server closed the connection inside an answer");
        }
        if (left > 0) {
            left -= read;
            if (left == 0 && !chunked) {
                finish(true);
            } else if (left == 0) {
                connection.line();
            }
        }
        return read;
    }

    /** Whether there is another chunk; what follows the last one is read as well. */
    private boolean nextChunk() throws IOException {
        String size = connection.line();
        int extension = size.indexOf(';');
        left = length((extension < 0 ? size : size.substring(0, extension)).trim(), 16);
        if (left > 0) {
            return true;
        }
        while (!connection.line().isEmpty()) {
            // Trailers say nothing that matters here.
        }
        finish(true);
        return false;
    }

    private void finish(boolean isWhole) {
        if (done) {
            return;
        }
        done = true;
        // A second less, since the server counts from when it sent the answer.
        long kept = keptSeconds - 1;
        boolean isReusable = isWhole && !closes && kept > 0 && connection.isDrained();
        if (isReusable) {
            connection.rest(TimeUnit.SECONDS.toNanos(kept));
        }
        release.accept(connection, isReusable);
    }

    @Override
    public void close() {
        if (done) {
            return;
        }
        try {
            byte[] rest = new byte[4 << 10];
            for (int read = 0; read < WORTH_READING && !done; ) {
                int part = read(rest, 0, rest.length);
                if (part < 0) {
                    return;
                }
                read += part;
            }
        } catch (IOException e) {
            // Whoever closes it does not want the rest.
        }
        finish(false);
    }
}
