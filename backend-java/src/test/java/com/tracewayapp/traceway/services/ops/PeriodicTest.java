package com.tracewayapp.traceway.services.ops;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PeriodicTest {
    @Test
    void everyWorkerRunsAtOnce() throws Exception {
        for (int i = 0; i < 500; i++) {
            CountDownLatch ran = new CountDownLatch(1);
            try (Periodic _ = Periodic.start("test", Duration.ofHours(1), ran::countDown)) {
                assertTrue(ran.await(5, TimeUnit.SECONDS), "worker " + i + " never ran");
            }
        }
    }

    @Test
    void aFailedRunDoesNotEndTheWorker() throws Exception {
        CountDownLatch runs = new CountDownLatch(3);
        try (Periodic _ = Periodic.start("test", Duration.ofMillis(5), () -> {
            runs.countDown();
            throw new IllegalStateException("expected by the test");
        })) {
            assertTrue(runs.await(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void aSpacedWorkerPausesAfterALongRun() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch first = new CountDownLatch(1);
        try (Periodic _ = Periodic.startSpaced("test", Duration.ofHours(1), _ -> {
            runs.incrementAndGet();
            first.countDown();
        })) {
            assertTrue(first.await(5, TimeUnit.SECONDS));
            Thread.sleep(50);
            assertEquals(1, runs.get());
        }
    }

    @Test
    void closingIsSeenByTheRunInProgress() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch ended = new CountDownLatch(1);
        Periodic periodic = Periodic.start("test", Duration.ofMillis(1), worker -> {
            started.countDown();
            while (!worker.stopping()) {
                Thread.onSpinWait();
            }
            ended.countDown();
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));
        periodic.close();
        assertTrue(ended.await(5, TimeUnit.SECONDS));
    }
}
