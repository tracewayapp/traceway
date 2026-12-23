package com.tracewayapp.traceway.mcp.protocol;

import com.tracewayapp.traceway.http.Ctx;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * The server-sent events answering a request. While nothing is written, a comment goes out from time to time, so that a
 * proxy does not take a slow tool for a dead connection.
 */
final class EventStream implements AutoCloseable {
    private static final byte[] EVENT = "event: message\ndata: ".getBytes(StandardCharsets.UTF_8);
    private static final byte[] END = "\n\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] KEEP_ALIVE = ":\n\n".getBytes(StandardCharsets.UTF_8);

    private final Ctx c;
    private final Duration keepAlive;
    private final Thread keeper;
    private long lastWrite = System.nanoTime();
    private boolean gone;
    private boolean closed;

    /** @param c with the headers of the response set; they are sent with the first event */
    EventStream(Ctx c, Duration keepAlive) {
        this.c = c;
        this.keepAlive = keepAlive;
        this.keeper = Thread.ofVirtual().name("mcp-keep-alive").start(this::keepAlive);
    }

    static void headers(Ctx c) {
        c.header("Cache-Control", "no-cache, no-transform");
        c.header("Content-Type", "text/event-stream");
        c.header("Connection", "keep-alive");
    }

    synchronized void message(byte[] json) {
        write(EVENT, json, END);
    }

    /** Whether the client stopped reading. */
    synchronized boolean gone() {
        return gone || c.clientGone();
    }

    private void write(byte[]... parts) {
        if (gone || closed) {
            return;
        }
        try {
            OutputStream out = c.stream();
            for (byte[] part : parts) {
                out.write(part);
            }
            out.flush();
            lastWrite = System.nanoTime();
        } catch (IOException e) {
            gone = true;
        }
    }

    private void keepAlive() {
        try {
            while (true) {
                long wait;
                synchronized (this) {
                    wait = keepAlive.toNanos() - (System.nanoTime() - lastWrite);
                    if (wait <= 0) {
                        write(KEEP_ALIVE);
                        wait = keepAlive.toNanos();
                    }
                }
                Thread.sleep(Duration.ofNanos(wait));
            }
        } catch (InterruptedException e) {
            // closed
        }
    }

    @Override
    public void close() {
        synchronized (this) {
            closed = true;
        }
        keeper.interrupt();
    }
}
