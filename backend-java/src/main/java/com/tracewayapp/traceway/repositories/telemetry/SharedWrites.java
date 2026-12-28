package com.tracewayapp.traceway.repositories.telemetry;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

/**
 * Stores what callers want to write at the same time in one go, since a store works more for every commit than for the rows in it.
 * A write waits while its turn is taken: the first one in line then takes along those behind it. As long as several come at the
 * same time, it also waits a little for those whose uploads are still being read. One on its own starts at once.
 *
 * @param <W> a write
 */
public final class SharedWrites<W> {
    /** Large uploads are written alone, so that nobody waits long for the rows of others. */
    private static final int MAX_ROWS = 20_000;
    /** A group waits for others for this part of the time that the one before it took to store, and not longer than the limit. */
    private static final int PAUSE_SHARE = 4;
    private static final Duration LONGEST_PAUSE = Duration.ofMillis(5);

    private final Consumer<List<W>> store;
    private final ToIntFunction<W> rows;
    private final Predicate<Throwable> refused;
    private final Semaphore turns;
    private final Queue<Waiting<W>> line = new ArrayDeque<>();
    private volatile long pauseNanos;

    /**
     * @param turns   how many groups are written at the same time
     * @param rows    how many rows a write has
     * @param refused whether a failure says that nothing of the group was stored and that it was for its content; each write of the
     *                group is then stored on its own, so none fails for the rows of another
     * @param store   stores all writes of a group or none
     */
    public SharedWrites(int turns, ToIntFunction<W> rows, Predicate<Throwable> refused, Consumer<List<W>> store) {
        this.turns = new Semaphore(turns, true);
        this.rows = rows;
        this.refused = refused;
        this.store = store;
    }

    private static final class Waiting<W> {
        private final W write;
        private final CompletableFuture<Void> stored = new CompletableFuture<>();
        private boolean taken;

        Waiting(W write) {
            this.write = write;
        }
    }

    /** Returns once the write is stored, and throws what kept it from being. */
    public void add(W write) {
        Waiting<W> own = new Waiting<>(write);
        synchronized (line) {
            line.add(own);
        }
        while (!isTaken(own)) {
            inTurn(() -> {
                store(isTaken(own) ? List.of() : next());
                return null;
            });
        }
        try {
            own.stored.join();
        } catch (CompletionException e) {
            throw e.getCause() instanceof RuntimeException failure ? failure : e;
        }
    }

    /** Runs something that must not happen during a write. */
    public <T> T inTurn(Supplier<T> work) {
        turns.acquireUninterruptibly();
        try {
            return work.get();
        } finally {
            turns.release();
        }
    }

    private boolean isTaken(Waiting<W> waiting) {
        synchronized (line) {
            return waiting.taken;
        }
    }

    private List<Waiting<W>> next() {
        if (pauseNanos > 0) {
            LockSupport.parkNanos(pauseNanos);
        }
        List<Waiting<W>> group = new ArrayList<>();
        int size = 0;
        synchronized (line) {
            for (Waiting<W> first = line.peek(); first != null; first = line.peek()) {
                size += rows.applyAsInt(first.write);
                if (!group.isEmpty() && size > MAX_ROWS) {
                    break;
                }
                first.taken = true;
                group.add(line.remove());
            }
        }
        return group;
    }

    private void store(List<Waiting<W>> group) {
        if (group.isEmpty()) {
            return;
        }
        long begun = System.nanoTime();
        try {
            store.accept(group.stream().map(waiting -> waiting.write).toList());
            group.forEach(waiting -> waiting.stored.complete(null));
        } catch (Throwable e) {
            if (group.size() > 1 && refused.test(e)) {
                group.forEach(waiting -> store(List.of(waiting)));
            } else {
                group.forEach(waiting -> waiting.stored.completeExceptionally(e));
            }
        }
        pauseNanos = group.size() == 1 ? 0 : Math.min((System.nanoTime() - begun) / PAUSE_SHARE, LONGEST_PAUSE.toNanos());
    }
}
