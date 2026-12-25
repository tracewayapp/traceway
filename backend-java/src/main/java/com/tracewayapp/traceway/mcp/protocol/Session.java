package com.tracewayapp.traceway.mcp.protocol;

import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** One client's connection to a server, which spans HTTP requests. */
final class Session {
    /** A request being answered. */
    static final class Call {
        private final CountDownLatch cancelled = new CountDownLatch(1);

        public void cancel() {
            cancelled.countDown();
        }

        boolean awaitCancelled(Duration time) throws InterruptedException {
            return cancelled.await(time.toNanos(), TimeUnit.NANOSECONDS);
        }
    }

    final String id;
    final int userId;
    final McpServer server;
    private final Duration idleTimeout;
    private final Map<Object, Call> calls = new HashMap<>();
    private boolean initialized;
    private boolean closed;
    private boolean streaming;
    private int posts;
    private long lastUsed = System.nanoTime();

    Session(String id, int userId, McpServer server, Duration idleTimeout) {
        this.id = id;
        this.userId = userId;
        this.server = server;
        this.idleTimeout = idleTimeout;
    }

    /** Whether the session can still be used; one that nobody posted to for the idle timeout cannot. */
    synchronized boolean live() {
        return !closed && (posts > 0 || System.nanoTime() - lastUsed < idleTimeout.toNanos());
    }

    synchronized void close() {
        closed = true;
        calls.values().forEach(Call::cancel);
    }

    synchronized void startPost() {
        posts++;
    }

    synchronized void endPost() {
        posts--;
        lastUsed = System.nanoTime();
    }

    /** False when it was initialized before. */
    synchronized boolean initialize() {
        boolean first = !initialized;
        initialized = true;
        return first;
    }

    synchronized boolean initialized() {
        return initialized;
    }

    /** Registers the requests, or answers the id of one that is still being answered and registers none. */
    synchronized Object begin(Collection<Object> ids) {
        for (Object id : ids) {
            if (calls.containsKey(id)) {
                return id;
            }
        }
        ids.forEach(id -> calls.put(id, new Call()));
        return null;
    }

    synchronized Call call(Object id) {
        return calls.get(id);
    }

    synchronized void end(Object id) {
        calls.remove(id);
    }

    synchronized void cancel(Object id) {
        Call call = calls.get(id);
        if (call != null) {
            call.cancel();
        }
    }

    /** Claims the stream a client may keep open for messages of the server; there is one per session. */
    synchronized boolean openStream() {
        if (streaming) {
            return false;
        }
        streaming = true;
        return true;
    }

    synchronized void closeStream() {
        streaming = false;
    }
}
