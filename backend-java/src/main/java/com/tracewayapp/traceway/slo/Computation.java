package com.tracewayapp.traceway.slo;

import com.tracewayapp.traceway.telemetry.read.SliBucket;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * The slices one tick reads for an objective: the recent ones again, then what was missed while no worker ran, then a stretch
 * of the history its window still lacks.
 *
 * @param backfillError what ended the last two early; the recent slices are good all the same. Null when nothing did
 */
record Computation(List<SliBucket> slices, Instant windowStart, Progress progress, Exception backfillError) {
    /** More than this is a gap, filled over several ticks. */
    private static final Duration MAX_CATCH_UP = Duration.ofHours(24);
    private static final Duration CHUNK = Duration.ofHours(6);
    private static final Duration METRIC_CHUNK = Duration.ofHours(24);
    private static final int MAX_BACKFILL_CHUNKS = 48;

    /**
     * How far an objective has been computed.
     *
     * @param lastClosed the end of the last whole slice
     * @param gapFrom null, like {@code gapTo}, without a gap
     */
    record Progress(Instant lastClosed, Instant historyFrom, Instant gapFrom, Instant gapTo) {}

    /**
     * @param horizon how far before the last computed slice the recent ones start
     * @param backfillUntil when to stop looking back, by {@link System#nanoTime}
     */
    static Computation of(SloBucketRepository sloBucketRepository, SliceReader sliceReader, Slo slo, Instant now,
            Duration horizon, long backfillUntil) throws IOException {
        if (slo.lastBucketAt() == null) {
            sloBucketRepository.deleteBySlo(slo.projectId(), slo.id());
        }
        Instant lastClosed = floor(now, slo.slice());
        Instant windowStart = lastClosed.minus(slo.window());
        Instant from = floor(lastClosed.minus(MAX_CATCH_UP), slo.slice());
        Instant gapFrom = slo.gapFrom();
        Instant gapTo = slo.gapTo();
        if (slo.lastBucketAt() != null) {
            Instant resume = floor(slo.lastBucketAt().minus(horizon), slo.slice());
            if (resume.isAfter(from)) {
                from = resume;
            } else if (resume.isBefore(from)) {
                gapFrom = gapFrom == null ? resume : earlier(gapFrom, resume);
                gapTo = from;
            }
        }
        List<SliBucket> slices = new ArrayList<>();
        for (Instant start = from; start.isBefore(lastClosed); start = start.plus(CHUNK)) {
            slices.addAll(sliceReader.read(slo, start, earlier(start.plus(CHUNK), lastClosed)));
        }

        Backfill backfill = new Backfill(sliceReader, slo, slices, backfillUntil);
        if (gapFrom != null && gapTo != null) {
            gapFrom = later(gapFrom, windowStart);
            gapTo = backfill.down(gapTo, gapFrom);
        }
        boolean gap = gapFrom != null && gapTo != null && gapTo.isAfter(gapFrom);
        Instant history = slo.historyFrom() == null ? from : earlier(from, slo.historyFrom());
        history = backfill.down(history, windowStart);
        return new Computation(slices, windowStart, new Progress(lastClosed, history, gap ? gapFrom : null, gap ? gapTo : null),
                backfill.error);
    }

    /** Reads backwards, the newest slices first, as far as the time of a tick allows. */
    private static final class Backfill {
    private final SliceReader sliceReader;
        private final Slo slo;
        private final List<SliBucket> slices;
        private final long until;
        private Exception error;

        Backfill(SliceReader sliceReader, Slo slo, List<SliBucket> slices, long until) {
        this.sliceReader = sliceReader;
            this.slo = slo;
            this.slices = slices;
            this.until = until;
        }

        /** Answers how far down from {@code top} it came. */
        Instant down(Instant top, Instant bottom) {
            Duration chunk = slo.sliKind().equals("metric") ? METRIC_CHUNK : CHUNK;
            Instant reached = top;
            for (int i = 0; error == null && reached.isAfter(bottom) && i < MAX_BACKFILL_CHUNKS
                    && System.nanoTime() - until < 0; i++) {
                Instant start = later(reached.minus(chunk), bottom);
                try {
                    slices.addAll(sliceReader.read(slo, start, reached));
                    reached = start;
                } catch (IOException | RuntimeException e) {
                    error = e;
                }
            }
            return reached;
        }
    }

    /** The start of the slice a time falls in. */
    static Instant floor(Instant at, Duration slice) {
        long seconds = slice.toSeconds();
        return Instant.ofEpochSecond(Math.floorDiv(at.getEpochSecond(), seconds) * seconds);
    }

    static Instant earlier(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    static Instant later(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }
}
