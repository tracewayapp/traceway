package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.models.synthetics.CheckIncident;
import com.tracewayapp.traceway.models.synthetics.CheckResult;
import com.tracewayapp.traceway.models.synthetics.CheckRun;
import com.tracewayapp.traceway.models.synthetics.CheckStatus;
import com.tracewayapp.traceway.models.synthetics.IncidentUpdate;
import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import com.tracewayapp.traceway.repositories.telemetry.CheckResultRepository;
import com.tracewayapp.traceway.repositories.transactional.CheckIncidentRepository;
import com.tracewayapp.traceway.repositories.transactional.CheckRunRepository;
import com.tracewayapp.traceway.repositories.transactional.IncidentUpdateRepository;
import com.tracewayapp.traceway.repositories.transactional.SyntheticCheckRepository;
import com.tracewayapp.traceway.services.notifications.CheckAlerts;
import com.tracewayapp.traceway.storage.ObjectStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** Stores what a run found: the monitor's state, its incident, its alerts, the history row and the artifacts. */
@Service
public class RunFinisher {
    /** Schedules the alerts of a transition inside the transaction that records it ({@link CheckAlerts}). */
    @FunctionalInterface
    interface TransitionWriter {
        Runnable write(CheckAlerts.Transition transition) throws Exception;
    }

    private static final Duration HISTORY_LIMIT = Duration.ofSeconds(10);

    private final Db db;
    private final SyntheticCheckRepository syntheticCheckRepository;
    private final CheckRunRepository checkRunRepository;
    private final CheckIncidentRepository checkIncidentRepository;
    private final IncidentUpdateRepository incidentUpdateRepository;
    private final CheckResultRepository checkResultRepository;
    private final ObjectStore objectStore;
    private final TransitionWriter alerts;
    private final AtomicLong executed = new AtomicLong();

    @Autowired
    public RunFinisher(Db db, SyntheticCheckRepository syntheticCheckRepository, CheckRunRepository checkRunRepository,
            CheckIncidentRepository checkIncidentRepository, IncidentUpdateRepository incidentUpdateRepository,
            CheckResultRepository checkResultRepository, ObjectStore objectStore, CheckAlerts checkAlerts) {
        this(db, syntheticCheckRepository, checkRunRepository, checkIncidentRepository, incidentUpdateRepository,
                checkResultRepository, objectStore, checkAlerts::persistStateChange);
    }

    RunFinisher(Db db, SyntheticCheckRepository syntheticCheckRepository, CheckRunRepository checkRunRepository,
            CheckIncidentRepository checkIncidentRepository, IncidentUpdateRepository incidentUpdateRepository,
            CheckResultRepository checkResultRepository, ObjectStore objectStore, TransitionWriter alerts) {
        this.db = db;
        this.syntheticCheckRepository = syntheticCheckRepository;
        this.checkRunRepository = checkRunRepository;
        this.checkIncidentRepository = checkIncidentRepository;
        this.incidentUpdateRepository = incidentUpdateRepository;
        this.checkResultRepository = checkResultRepository;
        this.objectStore = objectStore;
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
            committed = db.transaction(() -> record(run, claimedBy, outcome));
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
    private Optional<Runnable> record(CheckRun run, String claimedBy, Outcome outcome) throws Exception {
        SyntheticCheck check = syntheticCheckRepository.findByIdForUpdate(run.checkId()).orElse(null);
        if (check == null || !checkRunRepository.deleteClaimedBy(run.id(), claimedBy)) {
            return Optional.empty();
        }
        String from = check.currentStatus();
        boolean up = outcome.result().up();
        int failures = up ? 0 : check.consecutiveFailures() + 1;
        String to = up ? CheckStatus.UP : failures >= Math.max(1, check.failureThreshold()) ? CheckStatus.DOWN : from;
        Instant at = outcome.executedAt();
        boolean changed = !to.equals(from);
        syntheticCheckRepository.applyRunState(check.id(), to, failures, at, changed ? at : null);
        boolean wentDown = changed && to.equals(CheckStatus.DOWN);
        boolean recovered = changed && from.equals(CheckStatus.DOWN);
        if (wentDown) {
            openIncident(check, outcome);
        } else if (recovered) {
            resolveIncident(check, at);
        }
        if (!wentDown && !recovered) {
            return Optional.of(() -> { });
        }
        try {
            Runnable afterCommit = alerts.write(new CheckAlerts.Transition(check.id(), check.projectId(), check.name(), failures,
                    to, outcome.result().error()));
            return Optional.of(afterCommit == null ? () -> { } : afterCommit);
        } catch (Exception e) {
            throw new IllegalStateException("schedule monitor alerts: " + e.getMessage(), e);
        }
    }

    private void openIncident(SyntheticCheck check, Outcome outcome) {
        if (checkIncidentRepository.findOpenByCheck(check.id()).isPresent()) {
            return;
        }
        int id = checkIncidentRepository.open(new CheckIncident(0, check.id(), check.projectId(), null, "",
                outcome.executedAt(), null, outcome.result().error()));
        // The update is public and stays empty: the probe's error is for the team only.
        incidentUpdateRepository.create(IncidentUpdate.automatic(id, IncidentUpdate.INVESTIGATING, outcome.executedAt()));
    }

    private void resolveIncident(SyntheticCheck check, Instant at) {
        checkIncidentRepository.findOpenByCheck(check.id()).ifPresent(open -> {
            checkIncidentRepository.resolve(open.id(), at);
            incidentUpdateRepository.create(IncidentUpdate.automatic(open.id(), IncidentUpdate.RESOLVED, at));
        });
    }

    private void writeHistory(CheckRun run, Outcome found) {
        String prefix = "synthetics/" + run.projectId() + "/" + run.checkId() + "/" + run.id();
        Outcome outcome = found.storedAs(found.hasScreenshot() ? prefix + ".png" : found.screenshotKey(),
                found.hasOutput() ? prefix + ".log" : found.outputKey());
        ProbeResult result = outcome.result();
        try {
            checkResultRepository.insert(new CheckResult(run.projectId(), run.checkId(), run.id(), run.checkType(),
                    run.scheduledFor(), outcome.executedAt(), outcome.status(), result.latencyMs(), result.statusCode(),
                    result.error(), outcome.executedBy(), outcome.screenshotKey(), outcome.outputKey(),
                    result.tlsDaysRemaining()), HISTORY_LIMIT);
        } catch (RuntimeException e) {
            Log.error("failed to record check result (check=" + run.checkId() + " run=" + run.id() + ")", e);
            return;
        }
        if (outcome.hasScreenshot()) {
            store(run, "screenshot", outcome.screenshotKey(), result.screenshot());
        }
        if (outcome.hasOutput()) {
            store(run, "output", outcome.outputKey(), result.output().getBytes(StandardCharsets.UTF_8));
        }
    }

    private void store(CheckRun run, String what, String key, byte[] data) {
        try {
            objectStore.write(key, data);
        } catch (IOException e) {
            Log.error("failed to store check failure " + what + " (check=" + run.checkId() + ")", e);
        }
    }
}
