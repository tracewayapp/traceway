package com.tracewayapp.traceway.models.slo;

import java.time.Instant;

/** What one computation of an objective stores. */
public record Snapshot(String status, Double currentSli, Double budgetRemaining, Double burnRate1h, Double burnRate6h,
                Instant computedAt, Instant historyFrom, Instant lastBucketAt, Instant gapFrom, Instant gapTo) {

    /** The events an objective is judged by. */
    public record Sums(Events window, Events lastSixHours, Events lastHour) {}

    public static Snapshot of(Sums sums, double target, Instant now, Progress progress) {
        Events window = sums.window();
        Double sli = window.sli();
        boolean measured = window.total() > 0;
        return new Snapshot(window.status(target), sli == null ? null : (Double) (sli * 100), window.budgetRemaining(target),
                measured ? (Double) sums.lastHour().burnRate(target) : null,
                measured ? (Double) sums.lastSixHours().burnRate(target) : null, now, progress.historyFrom(),
                progress.lastClosed(), progress.gapFrom(), progress.gapTo());
    }
}
