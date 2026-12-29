package com.tracewayapp.traceway.repositories.telemetry;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

/**
 * Stores what callers want to write at the same time in one go, since a store works more for a commit than for the rows in it.
 * A write waits while others are stored: the first one in line then takes along those behind it. As long as several come at the
 * same time, it can also wait a little for those whose uploads are still being read. One on its own starts at once.
 *
 * @param <W> a write
 */
public final class SharedWrites<W> {
    /** Of a group, so that nobody waits long for the rows of others. */
    private static final int MAX_ROWS = 20_000;
    /** So many have to wait before another group is written beside those under way; with fewer the store has too many commits. */
    private static final int ROWS_FOR_NEXT = 5_000;
    /** A group waits for others for this part of the time that the one before it took to store, and not longer than its limit. */
    private static final int PAUSE_SHARE = 4;
    /** Such a limit. */
    public static final Duration SHORT_PAUSE = Duration.ofMillis(5);

    private final int turns;
    private final Duration longestPause;
    private final Consumer<List<W>> store;
    private final ToIntFunction<W> rows;
    private final Predicate<Throwable> refused;
    /** Guards the three below. */
    private final ReentrantLock lock = new ReentrantLock();
    private final Queue<Waiting<W>> line = new ArrayDeque<>();
    private long rowsInLine;
    private int turnsTaken;
    private volatile long pauseNanos;

    /**
     * @param turns   how many groups may be written at the same time; one after the other as long as few rows wait, since
     *                the store would only have more commits for them
     * @param longestPause how long a group waits for others at most; nothing when the store has time for smaller groups
     * @param rows    how many rows a write has
     * @param refused whether a failure says that nothing of the group was stored and that it was for its content; each write of
     *                the group is then stored on its own, so none fails for the rows of another
     * @param store   stores all writes of a group or none
     */
    public SharedWrites(int turns, Duration longestPause, ToIntFunction<W> rows, Predicate<Throwable> refused,
            Consumer<List<W>> store) {
        this.turns = turns;
        this.longestPause = longestPause;
        this.rows = rows;
        this.refused = refused;
        this.store = store;
    }

    private enum Call { HAS_TURN, IS_STORED }

    private static final class Waiting<W> {
        /** Null for other work that needs a turn. */
        private final W write;
        private final int rows;
        private final CompletableFuture<Call> call = new CompletableFuture<>();
        /** What kept it from being stored; set before the call. */
        private Throwable failure;

        Waiting(W write, int rows) {
            this.write = write;
            this.rows = rows;
        }
    }

    /** Returns once the write is stored, and throws what kept it from being. */
    public void add(W write) {
        Waiting<W> own = new Waiting<>(write, rows.applyAsInt(write));
        if (waitInLine(own) == Call.HAS_TURN) {
            List<Waiting<W>> group = List.of(own);
            try {
                group = groupOf(own);
                store(group);
            } finally {
                // First of all the next write starts: this group's callers have hundreds of answers to send.
                endTurn();
                group.forEach(waiting -> waiting.call.complete(Call.IS_STORED));
            }
        }
        if (own.failure != null) {
            throw own.failure instanceof RuntimeException failure ? failure : new CompletionException(own.failure);
        }
    }

    /** Runs something that must not happen during a write. */
    public <T> T inTurn(Supplier<T> work) {
        waitInLine(new Waiting<>(null, 0));
        try {
            return work.get();
        } finally {
            endTurn();
        }
    }

    private Call waitInLine(Waiting<W> own) {
        lock.lock();
        try {
            line.add(own);
            rowsInLine += own.rows;
            giveTurns();
        } finally {
            lock.unlock();
        }
        return own.call.join();
    }

    private void endTurn() {
        lock.lock();
        try {
            turnsTaken--;
            giveTurns();
        } finally {
            lock.unlock();
        }
    }

    /** Calls those first in line that may start now. */
    private void giveTurns() {
        while (!line.isEmpty() && (turnsTaken == 0 || turnsTaken < turns && rowsInLine >= ROWS_FOR_NEXT)) {
            turnsTaken++;
            next().call.complete(Call.HAS_TURN);
        }
    }

    private Waiting<W> next() {
        Waiting<W> first = line.remove();
        rowsInLine -= first.rows;
        return first;
    }

    private List<Waiting<W>> groupOf(Waiting<W> own) {
        if (pauseNanos > 0) {
            LockSupport.parkNanos(pauseNanos);
        }
        List<Waiting<W>> group = new ArrayList<>();
        group.add(own);
        long size = own.rows;
        lock.lock();
        try {
            for (Waiting<W> first = line.peek(); first != null && first.write != null; first = line.peek()) {
                size += first.rows;
                if (size > MAX_ROWS) {
                    break;
                }
                group.add(next());
            }
        } finally {
            lock.unlock();
        }
        return group;
    }

    private void store(List<Waiting<W>> group) {
        long begun = System.nanoTime();
        try {
            store.accept(group.stream().map(waiting -> waiting.write).toList());
        } catch (Throwable e) {
            if (group.size() > 1 && refused.test(e)) {
                group.forEach(waiting -> {
                    store(List.of(waiting));
                    waiting.call.complete(Call.IS_STORED);
                });
            } else {
                group.forEach(waiting -> waiting.failure = e);
            }
        }
        pauseNanos = group.size() == 1 ? 0 : Math.min((System.nanoTime() - begun) / PAUSE_SHARE, longestPause.toNanos());
    }
}
