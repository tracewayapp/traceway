package com.tracewayapp.traceway.services.clientmetrics;

import com.tracewayapp.traceway.models.clientmetrics.GuardEntry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Exchanges what the guard admitted with the other instances, so a cap is one number for the deployment. Between two calls
 * each instance can admit on its own, which is the only overshoot.
 */
final class GuardSync {
    private static final Duration OVERLAP = Duration.ofMinutes(2);
    private static final Duration SERIES_REFRESH = Duration.ofMinutes(1);
    private static final int MAX_UNSAVED = 20_000;

    private final Guard guard;
    private final PipelineConfig config;
    private List<GuardEntry> unsaved = new ArrayList<>();
    private Instant loadedAt;
    private Instant seriesLoadedAt = Instant.MIN;
    private long loadedDay;

    GuardSync(Guard guard, PipelineConfig config) {
        this.guard = guard;
        this.config = config;
    }

    synchronized void run(Instant now) {
        long day = Guard.day(now);
        unsaved.addAll(guard.takePending());
        if (config.store() == null) {
            unsaved.clear();
        } else {
            attempt(this::save);
            attempt(() -> load(day, now));
        }
        if (config.hotSeries() != null && !now.isBefore(seriesLoadedAt.plus(SERIES_REFRESH))) {
            seriesLoadedAt = now;
            attempt(() -> guard.mergeSeries(
                    config.hotSeries().read(Guard.startOf(day), guard.seriesBudget() / 2, 2 * guard.seriesBudget()), now));
        }
    }

    private void attempt(Runnable step) {
        try {
            step.run();
        } catch (RuntimeException e) {
            config.onError().accept(e);
        }
    }

    private void save() {
        if (unsaved.isEmpty()) {
            return;
        }
        try {
            config.store().save(unsaved);
            unsaved = new ArrayList<>();
        } catch (RuntimeException e) {
            int excess = unsaved.size() - MAX_UNSAVED;
            if (excess > 0) {
                unsaved = new ArrayList<>(unsaved.subList(excess, unsaved.size()));
            }
            throw e;
        }
    }

    private void load(long day, Instant now) {
        boolean sameDay = loadedAt != null && loadedDay == day;
        guard.merge(config.store().load(day, sameDay ? loadedAt.minus(OVERLAP) : Instant.EPOCH), now);
        boolean newDay = loadedAt != null && loadedDay != day;
        loadedAt = now;
        loadedDay = day;
        if (newDay) {
            config.store().prune(day - 1);
        }
    }
}
