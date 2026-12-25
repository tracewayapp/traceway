package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.synthetics.CheckRun;
import com.tracewayapp.traceway.models.synthetics.CheckType;
import com.tracewayapp.traceway.models.synthetics.HttpCheckConfig;
import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import com.tracewayapp.traceway.net.CallContext;
import com.tracewayapp.traceway.repositories.transactional.CheckRunRepository;
import com.tracewayapp.traceway.repositories.transactional.SyntheticCheckRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BooleanSupplier;
import tools.jackson.core.JacksonException;

/**
 * Claims queued runs for this process, probes them and stores the outcomes.
 *
 * <p>Every executor claims under a name of its own. {@link #stop} ends claiming, lets probes under way finish for a
 * moment, kills the browser scripts that are left and puts the rest back into the queue for the next process, so a deploy
 * does not leave a gap in the history.
 */
final class Executor {
    private static final int CLAIM_BATCH = 50;
    private static final Duration DRAIN = Duration.ofSeconds(2);
    /** How long killed browser scripts may take to die and to leave no directory behind. */
    private static final Duration KILL = Duration.ofMillis(500);
    private static final Set<String> REPEATABLE_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    record Claimed(CheckRun run, SyntheticCheck check) {}

    /** The runs won in one transaction; {@code full} when more may be waiting. */
    record Batch(List<Claimed> claimed, boolean full) {
        private static final Batch NONE = new Batch(List.of(), false);
    }

    private static final class StoppedException extends RuntimeException {
        StoppedException() {
            super("the executor is stopping", null, false, false);
        }
    }

    private final Db db;
    private final CheckRunRepository checkRunRepository;
    private final SyntheticCheckRepository syntheticCheckRepository;
    final String owner = "backend:" + UUID.randomUUID();
    private final Map<String, Probe> probes;
    private final RunFinisher finisher;
    private final Runnable wake;

    private final Set<Thread> claiming = new HashSet<>();
    /** The browser scripts under way. They lead process groups of their own, so they would outlive this process. */
    private final Set<CallContext> scripts = new HashSet<>();
    private int runningBatches;
    private boolean hasClaimed;
    private volatile boolean stopping;

    Executor(Db db, CheckRunRepository checkRunRepository, SyntheticCheckRepository syntheticCheckRepository, Map<String,
            Probe> probes, RunFinisher finisher, Runnable wake) {
        this.db = db;
        this.checkRunRepository = checkRunRepository;
        this.syntheticCheckRepository = syntheticCheckRepository;
        this.probes = probes;
        this.finisher = finisher;
        this.wake = wake;
    }

    boolean stopping() {
        return stopping;
    }

    /** Claims waiting runs of the given types and executes them, at most {@code concurrency} at a time. */
    void executeBatch(Instant now, Set<String> types, int concurrency) {
        Batch batch;
        try {
            batch = claim(now, types);
        } catch (RuntimeException e) {
            Log.error("synthetics executor claim failed", e);
            return;
        }
        if (batch.claimed().isEmpty()) {
            return;
        }
        try {
            Queue<Claimed> waiting = new ConcurrentLinkedQueue<>(batch.claimed());
            List<Thread> workers = new ArrayList<>();
            for (int i = 0; i < Math.min(concurrency, batch.claimed().size()); i++) {
                workers.add(Thread.ofVirtual().name("synthetic-probe").start(() -> {
                    for (Claimed next; !stopping && (next = waiting.poll()) != null; ) {
                        execute(next);
                    }
                }));
            }
            for (Thread worker : workers) {
                worker.join();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        } finally {
            batchDone();
        }
        if (batch.full()) {
            wake.run();
        }
    }

    // ---- claiming --------------------------------------------------------------------------------------------

    /** The caller must call {@link #batchDone} for a batch that is not empty. */
    Batch claim(Instant now, Set<String> types) {
        synchronized (this) {
            if (stopping) {
                return Batch.NONE;
            }
            claiming.add(Thread.currentThread());
        }
        Batch batch = Batch.NONE;
        try {
            batch = db.transaction(() -> claimWaiting(now, types));
            return batch;
        } catch (RuntimeException e) {
            if (stopping) {
                return Batch.NONE;
            }
            throw e;
        } finally {
            synchronized (this) {
                claiming.remove(Thread.currentThread());
                // stop() interrupts claims; the interrupt must not reach what this thread does next.
                if (stopping) {
                    Thread.interrupted();
                }
                if (!batch.claimed().isEmpty()) {
                    runningBatches++;
                }
                notifyAll();
            }
        }
    }

    private Batch claimWaiting(Instant now, Set<String> types) {
        List<CheckRun> waiting = checkRunRepository.findClaimable(types, now, CLAIM_BATCH);
        List<Claimed> won = new ArrayList<>();
        for (CheckRun run : waiting) {
            if (stopping) {
                throw new StoppedException();
            }
            synchronized (this) {
                hasClaimed = true;
            }
            if (!checkRunRepository.claim(run.id(), owner, now)) {
                continue;
            }
            syntheticCheckRepository.findById(run.checkId()).ifPresent(check -> won.add(new Claimed(run, check)));
        }
        return new Batch(won, waiting.size() == CLAIM_BATCH);
    }

    synchronized void batchDone() {
        runningBatches--;
        notifyAll();
    }

    // ---- executing -------------------------------------------------------------------------------------------

    private void execute(Claimed item) {
        try {
            if (!mayRepeat(item.check()) && !closePickupWindow(item.run())) {
                return;
            }
            Optional<Outcome> outcome = probe(item.check());
            if (outcome.isPresent()) {
                finisher.finish(item.run(), owner, outcome.get());
            }
        } catch (Exception e) {
            Log.error("synthetic run " + item.run().id(), e);
        }
    }

    /** False when the run must not be executed: its claim is gone, or it could not be protected from a second run. */
    private boolean closePickupWindow(CheckRun run) {
        try {
            return checkRunRepository.closePickupWindow(run.id(), owner);
        } catch (RuntimeException e) {
            if (!stopping) {
                Log.error("protect synthetic run " + run.id() + " from replay", e);
            }
            return false;
        }
    }

    /** Whether another process may send the same probe again after this one was stopped halfway. */
    static boolean mayRepeat(SyntheticCheck check) {
        return switch (check.checkType()) {
            case CheckType.TCP -> true;
            case CheckType.HTTP -> {
                try {
                    HttpCheckConfig config = RawJson.decode(check.config(), HttpCheckConfig.class);
                    yield REPEATABLE_METHODS.contains(HttpProbe.method(config));
                } catch (JacksonException e) {
                    yield false;
                }
            }
            default -> false;
        };
    }

    /** Empty for a browser script that was killed with this process, which says nothing about the site. */
    private Optional<Outcome> probe(SyntheticCheck check) {
        Instant started = Instant.now();
        Probe probe = probes.get(check.checkType());
        ProbeResult result;
        try (CallContext ctx = CallContext.withTimeout(RunLimits.timeout(check))) {
            if (probe == null) {
                result = ProbeResult.down(0, "unknown check type " + check.checkType());
            } else if (check.checkType().equals(CheckType.BROWSER)) {
                result = runScript(ctx, probe, check);
            } else {
                result = probe.run(ctx, check);
            }
            if (CallContext.CANCELED.equals(ctx.failure())) {
                return Optional.empty();
            }
        }
        return Optional.of(new Outcome(result, "embedded", started));
    }

    private ProbeResult runScript(CallContext ctx, Probe probe, SyntheticCheck check) {
        synchronized (this) {
            scripts.add(ctx);
            if (stopping) {
                ctx.cancel();
            }
        }
        try {
            return probe.run(ctx, check);
        } finally {
            synchronized (this) {
                scripts.remove(ctx);
                notifyAll();
            }
        }
    }

    // ---- stopping --------------------------------------------------------------------------------------------

    void stop(Duration budget) {
        long deadline = System.nanoTime() + budget.toNanos();
        long half = budget.dividedBy(2).toNanos();
        long drained = System.nanoTime() + Math.min(DRAIN.toNanos(), half);
        synchronized (this) {
            stopping = true;
            claiming.forEach(Thread::interrupt);
            try {
                if (!await(() -> claiming.isEmpty(), deadline) || !hasClaimed) {
                    return;
                }
                await(() -> runningBatches == 0, drained);
                scripts.forEach(CallContext::cancel);
                await(scripts::isEmpty, Math.min(deadline, System.nanoTime() + KILL.toNanos()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        release(deadline);
    }

    /** Waits on this monitor until the condition holds; false when the time is over first. */
    private boolean await(BooleanSupplier condition, long deadline) throws InterruptedException {
        while (!condition.getAsBoolean()) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                return false;
            }
            wait(left / 1_000_000 + 1);
        }
        return true;
    }

    /**
     * On a thread of its own, because waiting for the database connection has no limit that fits a shutdown. The interrupt
     * only ends the wait early: a connection can be handed over just before it arrives, so the clock decides whether the
     * runs go back.
     */
    private void release(long deadline) {
        Thread release = Thread.ofVirtual().start(() -> {
            try {
                db.main().inTransaction(() -> {
                    checkRunRepository.releaseClaimedBy(owner, Instant.now(), timeLeft(deadline));
                    return timeLeft(deadline);
                });
            } catch (RuntimeException e) {
                Log.error("failed to release claimed synthetic runs on shutdown", e);
            }
        });
        try {
            if (!release.join(Duration.ofNanos(Math.max(0, deadline - System.nanoTime())))) {
                release.interrupt();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Throws once the deadline has passed, which rolls back the transaction it is called in. */
    private static Duration timeLeft(long deadline) {
        long left = deadline - System.nanoTime();
        if (left <= 0) {
            throw new IllegalStateException(CallContext.DEADLINE_EXCEEDED);
        }
        return Duration.ofNanos(left);
    }
}
