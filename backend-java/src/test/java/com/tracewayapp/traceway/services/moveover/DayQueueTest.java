package com.tracewayapp.traceway.services.moveover;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DayQueueTest {
    private static final LocalDate NEWEST = LocalDate.of(2026, 9, 20);

    @Test
    void oneWorkerGoesFromTheNewestDayToTheOldest() {
        List<LocalDate> days = new ArrayList<>();
        DayQueue.run(NEWEST, NEWEST.minusDays(3), 1, new Cancellation(() -> false), days::add);
        assertEquals(List.of(NEWEST, NEWEST.minusDays(1), NEWEST.minusDays(2), NEWEST.minusDays(3)), days);
    }

    @Test
    void workersRunAtTheSameTimeAndNeverShareADay() {
        CountDownLatch both = new CountDownLatch(2);
        Set<LocalDate> days = ConcurrentHashMap.newKeySet();
        DayQueue.run(NEWEST, NEWEST.minusDays(5), 2, new Cancellation(() -> false), day -> {
            assertTrue(days.add(day), "day copied twice");
            both.countDown();
            await(both);
        });
        assertEquals(6, days.size());
    }

    @Test
    void aFailureEndsTheOtherWorkersAndIsKept() {
        CountDownLatch peerStarted = new CountDownLatch(1);
        AtomicBoolean peerEnded = new AtomicBoolean();
        Set<LocalDate> days = ConcurrentHashMap.newKeySet();
        Cancellation cancellation = new Cancellation(() -> false);
        IllegalStateException failure = new IllegalStateException("copy failed");
        assertSame(failure, assertThrows(IllegalStateException.class, () -> DayQueue.run(NEWEST, NEWEST.minusDays(5), 2, cancellation, day -> {
            days.add(day);
            if (day.equals(NEWEST)) {
                await(peerStarted);
                throw failure;
            }
            peerStarted.countDown();
            while (!cancellation.requested()) {
                Thread.onSpinWait();
            }
            peerEnded.set(true);
            cancellation.check();
        })));
        assertTrue(peerEnded.get(), "returned before the other worker ended");
        assertEquals(Set.of(NEWEST, NEWEST.minusDays(1)), days);
    }

    @Test
    void aStoppingServerEndsThePass() {
        AtomicBoolean stopping = new AtomicBoolean();
        assertThrows(CancellationException.class, () -> DayQueue.run(NEWEST, NEWEST.minusDays(5), 1,
                new Cancellation(stopping::get), _ -> stopping.set(true)));
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
