package com.tracewayapp.traceway.util;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkerTest {
    /** The loop must not mistake a thread that is faster than {@link Worker#start} for one that was stopped. */
    @Test
    void everyStartedWorkerRuns() throws InterruptedException {
        for (int i = 0; i < 2000; i++) {
            CountDownLatch ran = new CountDownLatch(1);
            Worker worker = new Worker("test", ran::countDown);
            worker.start(Duration.ofHours(1));
            worker.wake();
            assertTrue(ran.await(5, TimeUnit.SECONDS), "worker " + i + " never ran");
            worker.stop();
        }
    }
}
