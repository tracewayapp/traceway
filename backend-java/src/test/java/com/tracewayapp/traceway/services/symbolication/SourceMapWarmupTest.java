package com.tracewayapp.traceway.services.symbolication;

import com.tracewayapp.traceway.services.symbolication.cache.ArtifactCache;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceMapWarmupTest {
    private static final int WORKERS = 2;

    private final UUID project = UUID.randomUUID();
    private final CountDownLatch gate = new CountDownLatch(1);
    private final Semaphore started = new Semaphore(0);
    private final SourceMapWarmup warmup = new SourceMapWarmup(ArtifactCache.inMemory(1, 1, data -> true),
            new SymbolFiles(MemoryObjects::new), upload -> {
                started.release();
                try {
                    gate.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

    private boolean enqueue(int number) {
        return warmup.enqueue(project, SourceMapFiles.of(project, "bundle-" + number));
    }

    private void fillWorkers() throws InterruptedException {
        for (int i = 0; i < WORKERS; i++) {
            assertTrue(enqueue(i));
        }
        assertTrue(started.tryAcquire(WORKERS, 5, TimeUnit.SECONDS));
    }

    @AfterEach
    void stop() {
        gate.countDown();
        warmup.stop();
    }

    @Test
    void refusesWhatTheQueueHasNoRoomFor() throws Exception {
        fillWorkers();
        for (int i = WORKERS; i < WORKERS + SourceMapWarmup.QUEUE; i++) {
            assertTrue(enqueue(i));
        }
        assertFalse(enqueue(10_000));
        assertFalse(enqueue(10_001));
        assertEquals(2, warmup.dropped());
        assertFalse(enqueue(WORKERS + 1));
        assertEquals(2, warmup.dropped());
        assertEquals(WORKERS + SourceMapWarmup.QUEUE, warmup.backlog());
        assertEquals(0, started.availablePermits());
    }

    /** 274 files with debug ids: a job per bundle and one per alias. */
    @Test
    void holdsTheUploadOfAnAppThatSplitsItsCode() throws Exception {
        fillWorkers();
        for (int i = WORKERS; i < 548; i++) {
            enqueue(i);
        }
        assertEquals(0, warmup.dropped());
        assertEquals(548, warmup.backlog());
    }
}
