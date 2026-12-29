package com.tracewayapp.traceway.repositories.telemetry;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** Writes are numbers here, stored as groups; a write of 1 holds the turn until the others wait. */
class SharedWritesTest {
    private static final class Refused extends RuntimeException {}

    private static final class Lost extends RuntimeException {}

    private final List<List<Integer>> stored = Collections.synchronizedList(new ArrayList<>());

    private List<Throwable> run(Consumer<List<Integer>> store, Integer... others) {
        return run(1, store, others);
    }

    /** Runs the write 1, then all others while it is under way, and returns how each of them ended. */
    private List<Throwable> run(int turns, Consumer<List<Integer>> store, Integer... others) {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch waiting = new CountDownLatch(1);
        SharedWrites<Integer> writes = new SharedWrites<>(turns, SharedWrites.SHORT_PAUSE, write -> write,
                Refused.class::isInstance, group -> {
            if (group.equals(List.of(1))) {
                started.countDown();
                assertDoesNotThrow(() -> waiting.await());
            }
            store.accept(group);
            stored.add(group);
        });
        return assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
            try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                Future<?> first = threads.submit(() -> writes.add(1));
                started.await();
                List<Future<?>> later = new ArrayList<>();
                for (Integer write : others) {
                    CountDownLatch running = new CountDownLatch(1);
                    Thread[] thread = new Thread[1];
                    later.add(threads.submit(() -> {
                        thread[0] = Thread.currentThread();
                        running.countDown();
                        writes.add(write);
                    }));
                    running.await();
                    while (thread[0].getState() != Thread.State.WAITING && thread[0].isAlive()) {
                        Thread.sleep(1);
                    }
                }
                waiting.countDown();
                first.get();
                List<Throwable> ends = new ArrayList<>();
                for (Future<?> write : later) {
                    ends.add(end(write));
                }
                return ends;
            }
        });
    }

    /** What a write failed with, null when it did not. */
    private static Throwable end(Future<?> write) throws InterruptedException {
        try {
            write.get();
            return null;
        } catch (ExecutionException e) {
            return e.getCause();
        }
    }

    @Test
    void whatWaitsIsStoredTogetherInItsOrder() {
        assertEquals(Collections.nCopies(3, null), run(group -> {}, 2, 3, 4));
        assertEquals(List.of(List.of(1), List.of(2, 3, 4)), stored);
    }

    @Test
    void aLargeWriteDoesNotTakeOthersAlong() {
        run(group -> {}, 2, 19_999, 3, 30_000, 4);
        assertEquals(List.of(List.of(1), List.of(2), List.of(19_999), List.of(3), List.of(30_000), List.of(4)), stored);
    }

    @Test
    void othersFollowAGroup() {
        assertEquals(Collections.nCopies(4, null), run(group -> {}, 2, 3, 19_999, 4));
        assertEquals(List.of(List.of(1), List.of(2, 3), List.of(19_999), List.of(4)), stored);
    }

    @Test
    void manyRowsDoNotWaitForTheGroupBeforeThem() {
        assertEquals(Collections.nCopies(4, null), run(2, group -> {}, 5_000, 2, 3, 4));
        assertEquals(List.of(List.of(5_000), List.of(1), List.of(2, 3, 4)), stored);
    }

    @Test
    void manyRowsWaitWhenAllTurnsAreTaken() {
        assertEquals(Collections.nCopies(2, null), run(1, group -> {}, 5_000, 5_000));
        assertEquals(List.of(List.of(1), List.of(5_000, 5_000)), stored);
    }

    @Test
    void aRefusedWriteFailsAlone() {
        Refused refused = new Refused();
        assertEquals(Arrays.asList(null, refused, null), run(group -> {
            if (group.contains(3)) {
                throw refused;
            }
        }, 2, 3, 4));
        assertEquals(List.of(List.of(1), List.of(2), List.of(4)), stored);
    }

    /** Nobody knows what a store kept that broke off, so writing again could store rows twice. */
    @Test
    void anUnknownEndFailsTheWholeGroup() {
        Lost lost = new Lost();
        assertEquals(List.of(lost, lost, lost), run(group -> {
            if (group.contains(3)) {
                throw lost;
            }
        }, 2, 3, 4));
        assertEquals(List.of(List.of(1)), stored);
    }
}
