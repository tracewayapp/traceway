package com.tracewayapp.traceway.services.sdkconfig;

import com.tracewayapp.traceway.models.sdkconfig.CaptureStage;
import com.tracewayapp.traceway.services.sdkconfig.CaptureProgressRecorder.Key;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CaptureProgressRecorderTest {
    private static final class MovableClock extends Clock {
        private Instant now = Instant.parse("2026-11-12T09:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private final UUID project = UUID.randomUUID();
    private final UUID capture = UUID.randomUUID();
    private final MovableClock clock = new MovableClock();
    private final List<Map<Key, Instant>> batches = new ArrayList<>();
    private boolean fails;
    private final CaptureProgressRecorder recorder = new CaptureProgressRecorder(batch -> {
        batches.add(batch);
        if (fails) {
            throw new IllegalStateException("database is locked");
        }
    }, clock);

    @Test
    void writesEachStageOnce() {
        for (int i = 0; i < 50; i++) {
            recorder.mark(project, capture, CaptureStage.DELIVERED);
        }
        recorder.mark(project, capture, CaptureStage.APPLIED);
        recorder.mark(UUID.randomUUID(), capture, CaptureStage.DELIVERED);
        recorder.drain();
        assertEquals(1, batches.size());
        assertEquals(3, batches.getFirst().size());

        recorder.mark(project, capture, CaptureStage.DELIVERED);
        recorder.mark(project, capture, CaptureStage.APPLIED);
        recorder.drain();
        assertEquals(1, batches.size());
    }

    @Test
    void doesNotQueueAStageNotedWhileItIsWritten() {
        CaptureProgressRecorder[] self = new CaptureProgressRecorder[1];
        int[] writes = {0};
        self[0] = new CaptureProgressRecorder(batch -> {
            writes[0]++;
            self[0].mark(project, capture, CaptureStage.RECEIVED);
        }, clock);
        self[0].mark(project, capture, CaptureStage.RECEIVED);
        self[0].drain();
        self[0].drain();
        assertEquals(1, writes[0]);
    }

    @Test
    void retriesAFailedWriteWithTheNextReport() {
        fails = true;
        recorder.mark(project, capture, CaptureStage.RECEIVED);
        recorder.drain();
        recorder.drain();
        assertEquals(1, batches.size());

        fails = false;
        recorder.mark(project, capture, CaptureStage.RECEIVED);
        recorder.drain();
        recorder.mark(project, capture, CaptureStage.RECEIVED);
        recorder.drain();
        assertEquals(2, batches.size());
    }

    @Test
    void stampsAStageWithTheTimeItWasNoted() {
        Instant noted = clock.now;
        recorder.mark(project, capture, CaptureStage.DELIVERED);
        clock.now = noted.plusSeconds(60);
        recorder.drain();
        assertEquals(noted, batches.getFirst().get(new Key(project, capture, CaptureStage.DELIVERED)));
    }

    @Test
    void boundsWhatIsPending() {
        for (int i = 0; i < CaptureProgressRecorder.MAX_PENDING + 10; i++) {
            recorder.mark(project, UUID.randomUUID(), CaptureStage.RECEIVED);
        }
        recorder.drain();
        assertEquals(CaptureProgressRecorder.MAX_PENDING, batches.getFirst().size());
    }

    @Test
    void forgetsStagesLongerAgoThanACaptureLasts() {
        recorder.mark(project, capture, CaptureStage.RECEIVED);
        recorder.drain();
        clock.now = clock.now.plus(Duration.ofHours(26));
        recorder.mark(project, UUID.randomUUID(), CaptureStage.RECEIVED);
        recorder.drain();
        recorder.mark(project, capture, CaptureStage.RECEIVED);
        recorder.drain();
        assertEquals(3, batches.size());
    }

    @Test
    void survivesAWriteThatThrows() throws InterruptedException {
        CountDownLatch written = new CountDownLatch(1);
        int[] writes = {0};
        CaptureProgressRecorder failsFirst = new CaptureProgressRecorder(batch -> {
            if (writes[0]++ == 0) {
                throw new IllegalStateException("broken driver");
            }
            written.countDown();
        }, clock);
        Thread worker = failsFirst.start();
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (written.getCount() > 0 && System.nanoTime() < deadline) {
                failsFirst.mark(project, capture, CaptureStage.RECEIVED);
                written.await(5, TimeUnit.MILLISECONDS);
            }
            assertTrue(written.getCount() == 0);
        } finally {
            worker.interrupt();
        }
    }
}
