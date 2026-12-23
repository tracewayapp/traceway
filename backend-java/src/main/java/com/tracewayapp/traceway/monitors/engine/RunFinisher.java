package com.tracewayapp.traceway.monitors.engine;

import com.tracewayapp.traceway.alerting.CheckAlerts;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.monitors.model.CheckIncident;
import com.tracewayapp.traceway.monitors.model.CheckResult;
import com.tracewayapp.traceway.monitors.model.CheckRun;
import com.tracewayapp.traceway.monitors.model.CheckStatus;
import com.tracewayapp.traceway.monitors.model.IncidentUpdate;
import com.tracewayapp.traceway.monitors.model.SyntheticCheck;
import com.tracewayapp.traceway.monitors.store.CheckIncidentRepository;
import com.tracewayapp.traceway.monitors.store.CheckResultRepository;
import com.tracewayapp.traceway.monitors.store.CheckRunRepository;
import com.tracewayapp.traceway.monitors.store.IncidentUpdateRepository;
import com.tracewayapp.traceway.monitors.store.SyntheticCheckRepository;
import com.tracewayapp.traceway.storage.ObjectStore;
import org.jdbi.v3.core.Handle;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/** Stores what a run found: the monitor's state, its incident, its alerts, the history row and the artifacts. */
public final class RunFinisher {
    /** Schedules the alerts of a transition inside the transaction that records it ({@link CheckAlerts}). */
    @FunctionalInterface
    interface TransitionWriter {
        Runnable write(Handle tx, CheckAlerts.Transition transition) throws Exception;
    }

    private static final Duration HISTORY_LIMIT = Duration.ofSeconds(10);

    private final TransitionWriter alerts;
    private final AtomicLong executed = new AtomicLong();

    public RunFinisher() {
        this(CheckAlerts::persistStateChange);
    }

    RunFinisher(TransitionWriter alerts) {
        this.alerts = alerts;
    }

    long executedTotal() {
        return executed.get();
    }

    /**
     * Commits the state, the incident, the alerts and the end of the claim together. The history row and the artifacts
     * follow the commit, so a failing telemetry store or disk never undoes a transition.
     *
     * @return whether this call finished the run; false when somebody else owns it by now
     * @throws Exception when the main database cannot store the run: nothing was committed and the claim stays
     */
    public boolean finish(CheckRun run, String claimedBy, Outcome outcome) throws Exception {
        Optional<Runnable> committed;
        try {
            committed = Db.transaction(tx -> record(tx, run, claimedBy, outcome));
        } catch (Exception e) {
            throw new IllegalStateException("failed to finalize check run " + run.id() + ": " + e.getMessage(), e);
        }
        if (committed.isEmpty()) {
            return false;
        }
        committed.get().run();
        executed.incrementAndGet();
        writeHistory(run, outcome);
        return true;
    }

    /** What to do after the commit, or empty when the claim was lost. */
    private Optional<Runnable> record(Handle tx, CheckRun run, String claimedBy, Outcome outcome) throws Exception {
        SyntheticCheck check = SyntheticCheckRepository.get().findByIdForUpdate(tx, run.checkId()).orElse(null);
        if (check == null || !CheckRunRepository.get().deleteClaimedBy(tx, run.id(), claimedBy)) {
            return Optional.empty();
        }
        String from = check.currentStatus();
        boolean up = outcome.result().up();
        int failures = up ? 0 : check.consecutiveFailures() + 1;
        String to = up ? CheckStatus.UP : failures >= Math.max(1, check.failureThreshold()) ? CheckStatus.DOWN : from;
        Instant at = outcome.executedAt();
        boolean changed = !to.equals(from);
        SyntheticCheckRepository.get().applyRunState(tx, check.id(), to, failures, at, changed ? at : null);
        boolean wentDown = changed && to.equals(CheckStatus.DOWN);
        boolean recovered = changed && from.equals(CheckStatus.DOWN);
        if (wentDown) {
            openIncident(tx, check, outcome);
        } else if (recovered) {
            resolveIncident(tx, check, at);
        }
        if (!wentDown && !recovered) {
            return Optional.of(() -> { });
        }
        try {
            Runnable afterCommit = alerts.write(tx, new CheckAlerts.Transition(check.id(), check.projectId(), check.name(), failures,
                    to, outcome.result().error()));
            return Optional.of(afterCommit == null ? () -> { } : afterCommit);
        } catch (Exception e) {
            throw new IllegalStateException("schedule monitor alerts: " + e.getMessage(), e);
        }
    }

    private static void openIncident(Handle tx, SyntheticCheck check, Outcome outcome) {
        if (CheckIncidentRepository.get().findOpenByCheck(tx, check.id()).isPresent()) {
            return;
        }
        int id = CheckIncidentRepository.get().open(tx, new CheckIncident(0, check.id(), check.projectId(), null, "",
                outcome.executedAt(), null, outcome.result().error()));
        // The update is public and stays empty: the probe's error is for the team only.
        IncidentUpdateRepository.get().create(tx, IncidentUpdate.automatic(id, IncidentUpdate.INVESTIGATING, outcome.executedAt()));
    }

    private static void resolveIncident(Handle tx, SyntheticCheck check, Instant at) {
        CheckIncidentRepository.get().findOpenByCheck(tx, check.id()).ifPresent(open -> {
            CheckIncidentRepository.get().resolve(tx, open.id(), at);
            IncidentUpdateRepository.get().create(tx, IncidentUpdate.automatic(open.id(), IncidentUpdate.RESOLVED, at));
        });
    }

    private static void writeHistory(CheckRun run, Outcome found) {
        String prefix = "synthetics/" + run.projectId() + "/" + run.checkId() + "/" + run.id();
        Outcome outcome = found.storedAs(found.hasScreenshot() ? prefix + ".png" : found.screenshotKey(),
                found.hasOutput() ? prefix + ".log" : found.outputKey());
        ProbeResult r = outcome.result();
        try {
            CheckResultRepository.get().insert(new CheckResult(run.projectId(), run.checkId(), run.id(), run.checkType(),
                    run.scheduledFor(), outcome.executedAt(), outcome.status(), r.latencyMs(), r.statusCode(), r.error(),
                    outcome.executedBy(), outcome.screenshotKey(), outcome.outputKey(), r.tlsDaysRemaining()), HISTORY_LIMIT);
        } catch (RuntimeException e) {
            Log.error("failed to record check result (check=" + run.checkId() + " run=" + run.id() + ")", e);
            return;
        }
        if (outcome.hasScreenshot()) {
            store(run, "screenshot", outcome.screenshotKey(), r.screenshot());
        }
        if (outcome.hasOutput()) {
            store(run, "output", outcome.outputKey(), r.output().getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void store(CheckRun run, String what, String key, byte[] data) {
        try {
            ObjectStore.get().write(key, data);
        } catch (IOException e) {
            Log.error("failed to store check failure " + what + " (check=" + run.checkId() + ")", e);
        }
    }
}
