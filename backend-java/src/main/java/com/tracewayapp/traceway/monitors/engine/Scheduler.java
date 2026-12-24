package com.tracewayapp.traceway.monitors.engine;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitors.engine.SyntheticsSettings.BrowserMode;
import com.tracewayapp.traceway.monitors.model.CheckResult;
import com.tracewayapp.traceway.monitors.model.CheckRun;
import com.tracewayapp.traceway.monitors.model.CheckStatus;
import com.tracewayapp.traceway.monitors.model.CheckType;
import com.tracewayapp.traceway.monitors.model.SyntheticCheck;
import com.tracewayapp.traceway.monitors.store.CheckResultRepository;
import com.tracewayapp.traceway.monitors.store.CheckRunRepository;
import com.tracewayapp.traceway.monitors.store.SyntheticCheckRepository;
import org.jdbi.v3.core.Handle;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** Queues the runs that are due, returns runs whose executor died, and records the ones nobody executed in time. */
final class Scheduler {
    /** The outbox holds 824737003, the escalator 824737002, the backfill 824737001. */
    private static final int ADVISORY_LOCK = 824737004;
    /** Longer than the longest probe and the work after it, so a living executor never loses its claim. */
    static final Duration STALE_CLAIM_AGE = Duration.ofMinutes(5);
    private static final int BATCH = 200;
    private static final int EXPIRED_BATCH = 500;
    private static final Duration HISTORY_LIMIT = Duration.ofSeconds(30);

    private record Tick(List<CheckRun> missed, int queued, boolean moreDue) {}

    private final Db db;
    private final CheckResultRepository checkResultRepository;
    private final CheckRunRepository checkRunRepository;
    private final SyntheticCheckRepository syntheticCheckRepository;
    private final BrowserMode browserMode;
    private final Runnable wake;
    private final AtomicLong missed = new AtomicLong();

    /** {@code wake} tells the executors that runs may be waiting. */
    Scheduler(Db db, CheckResultRepository checkResultRepository, CheckRunRepository checkRunRepository,
            SyntheticCheckRepository syntheticCheckRepository, BrowserMode browserMode, Runnable wake) {
        this.db = db;
        this.checkResultRepository = checkResultRepository;
        this.checkRunRepository = checkRunRepository;
        this.syntheticCheckRepository = syntheticCheckRepository;
        this.browserMode = browserMode;
        this.wake = wake;
    }

    long missedTotal() {
        return missed.get();
    }

    void tick(Instant now) {
        Tick tick;
        try {
            tick = db.transaction(tx -> schedule(tx, now));
        } catch (RuntimeException e) {
            Log.errorOnSpan("synthetics scheduler tick failed", e);
            return;
        }
        if (tick.missed().isEmpty() && tick.queued() == 0) {
            Monitoring.skipTask();
        }
        // After the commit: a crash in between leaves a gap in the history, never a duplicate.
        for (CheckRun run : tick.missed()) {
            missed.incrementAndGet();
            try {
                checkResultRepository.insert(new CheckResult(run.projectId(), run.checkId(), run.id(), run.checkType(),
                        run.scheduledFor(), now, CheckStatus.MISSED, 0, 0, "", "scheduler", "", "", -1), HISTORY_LIMIT);
            } catch (RuntimeException e) {
                Log.errorOnSpan("failed to record missed check result (check=" + run.checkId() + " run=" + run.id() + ")", e);
            }
        }
        if (tick.queued() > 0 || tick.moreDue()) {
            wake.run();
        }
    }

    private Tick schedule(Handle tx, Instant now) {
        CheckRunRepository runs = checkRunRepository;
        SyntheticCheckRepository checks = syntheticCheckRepository;
        if (!db.isSqlite()) {
            tx.execute("SELECT pg_advisory_xact_lock(" + ADVISORY_LOCK + ")");
        }
        runs.reclaimStaleClaimed(tx, now.minus(STALE_CLAIM_AGE));
        List<CheckRun> expired = new ArrayList<>();
        for (CheckRun run : runs.findExpiredQueued(tx, now, EXPIRED_BATCH)) {
            if (runs.deleteExpiredQueued(tx, run.id(), now)) {
                expired.add(run);
            }
        }
        List<SyntheticCheck> due = checks.findDueEnabled(tx, now, BATCH);
        int queued = 0;
        for (SyntheticCheck check : due) {
            // Nobody executes browser runs while the mode is off, so queueing them would only record misses. The check
            // still moves on, and resumes on schedule when the mode comes back.
            if (browserMode != BrowserMode.OFF || !check.checkType().equals(CheckType.BROWSER)) {
                runs.enqueue(tx, CheckRun.queued(check, now, SyntheticsSettings.runExpiry(now, check.intervalSeconds()), now));
                queued++;
            }
            checks.setNextRun(tx, check.id(), now.plusSeconds(check.intervalSeconds()));
        }
        return new Tick(expired, queued, due.size() == BATCH);
    }
}
