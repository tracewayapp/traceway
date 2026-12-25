package com.tracewayapp.traceway.services.slo;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.lifecycle.BackgroundWork;
import com.tracewayapp.traceway.models.slo.Slo;
import com.tracewayapp.traceway.models.slo.Snapshot;
import com.tracewayapp.traceway.models.telemetry.SliBucket;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.telemetry.DeadlineExceededException;
import com.tracewayapp.traceway.repositories.telemetry.ReadDeadline;
import com.tracewayapp.traceway.repositories.telemetry.SloBucketRepository;
import com.tracewayapp.traceway.repositories.transactional.SloRepository;
import com.tracewayapp.traceway.repositories.transactional.SloShardRepository;
import com.tracewayapp.traceway.services.clientmetrics.BackendInstances;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.Worker;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** Computes the objectives this instance owns: reads their slices, stores them and writes the snapshots. */
@Service
public class SloWorker extends BackgroundWork implements BackendInstances {
    /** Looking back is what a tick does with the time it has left. */
    private static final Duration BACKFILL_BUDGET = Duration.ofSeconds(5);
    /** Slices are stored and leases renewed after every group. */
    private static final int GROUP_SIZE = 200;
    private static final int INSERT_BATCH = 50_000;
    private static final Duration RETENTION = Duration.ofDays(120);
    private static final Duration PRUNE_INTERVAL = Duration.ofHours(24);

    private final Db db;
    private final SloRepository sloRepository;
    private final SloBucketRepository sloBucketRepository;
    private final SliceReader sliceReader;
    private final Duration poll;
    private final int threads;
    private final Duration timeout;
    private final Shards shards;
    private final WindowSums windows;
    private final Worker loop = new Worker("slo", this::tick);

    private final AtomicLong computed = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();
    private final AtomicLong timeouts = new AtomicLong();
    private volatile long tickStarted;
    private volatile SloHealth.Tick lastTick;
    private Instant lastPrune = Instant.EPOCH;
    private int ticks;

    @Autowired
    SloWorker(Db db, SloRepository sloRepository, SloShardRepository sloShardRepository, SloBucketRepository sloBucketRepository,
            SliceReader sliceReader, Config config) {
        this(db, sloRepository, sloShardRepository, sloBucketRepository, sliceReader, config,
                config.workers().sloTimeout());
    }

    /** @param timeout how long one objective may take */
    SloWorker(Db db, SloRepository sloRepository, SloShardRepository sloShardRepository, SloBucketRepository sloBucketRepository,
            SliceReader sliceReader, Config config, Duration timeout) {
        this.db = db;
        this.sloRepository = sloRepository;
        this.sloBucketRepository = sloBucketRepository;
        this.sliceReader = sliceReader;
        poll = config.workers().sloPoll();
        threads = config.workers().sloThreads();
        this.timeout = timeout;
        shards = new Shards(sloShardRepository, db, poll);
        windows = new WindowSums(sloBucketRepository);
    }

    @Override
    protected void begin() {
        loop.wake();
        loop.start(poll);
    }

    /** Computes now instead of at the next poll. */
    public void wake() {
        loop.wake();
    }

    @Override
    protected void end() {
        try {
            shards.stop();
        } catch (RuntimeException e) {
            Log.error("failed to release SLO shards", e);
        }
        loop.stop();
    }

    private void tick() {
        Monitoring.runTask("slo.compute", () -> run(Instant.now()));
    }

    /** One objective on its way through a tick. */
    private static final class Run {
        final Slo slo;
        Computation computed;
        Exception error;
        boolean timedOut;
        boolean full;
        long nanos;

        Run(Slo slo) {
            this.slo = slo;
        }

        void failed(Exception e) {
            error = e;
            timedOut |= isTimeout(e);
        }

        private static boolean isTimeout(Exception e) {
            return e instanceof DeadlineExceededException;
        }
    }

    void run(Instant now) {
        Set<Integer> owned;
        try {
            owned = shards.claim();
        } catch (RuntimeException e) {
            Log.errorOnSpan("failed to lease SLO shards", e);
            return;
        }
        if (owned.isEmpty()) {
            windows.retain(Set.of());
            Monitoring.skipTask();
            return;
        }
        long started = System.nanoTime();
        tickStarted = started;
        try {
            List<Slo> slos = mine(owned);
            windows.retain(slos.stream().map(Slo::id).collect(Collectors.toSet()));
            if (!slos.isEmpty()) {
                // Another one goes first every time, so a tick that runs out of time to look back is fair.
                Collections.rotate(slos, -(ticks % slos.size()));
            }
            ticks++;
            lastTick = compute(slos, now, started);
            boolean pruned = owned.contains(0) && prune(now);
            if (slos.isEmpty() && !pruned) {
                Monitoring.skipTask();
            }
        } catch (RuntimeException e) {
            Log.errorOnSpan("failed to load enabled SLOs", e);
        } finally {
            tickStarted = 0;
        }
    }

    private List<Slo> mine(Set<Integer> owned) {
        return db.transaction(() -> sloRepository.findEnabled()).stream()
                .filter(slo -> owned.contains(Shards.of(slo.id()))).collect(Collectors.toCollection(ArrayList::new));
    }

    private boolean prune(Instant now) {
        if (Duration.between(lastPrune, now).compareTo(PRUNE_INTERVAL) < 0) {
            return false;
        }
        try {
            sloBucketRepository.pruneBefore(now.minus(RETENTION));
            lastPrune = now;
            return true;
        } catch (RuntimeException e) {
            Log.errorOnSpan("failed to prune slo buckets", e);
            return false;
        }
    }

    SloHealth.Tick compute(List<Slo> slos, Instant now, long started) {
        long backfillUntil = System.nanoTime() + BACKFILL_BUDGET.toNanos();
        List<Run> runs = slos.stream().map(Run::new).toList();
        long[] phases = new long[3];
        try (ExecutorService pool = Executors.newFixedThreadPool(threads, Thread.ofPlatform().daemon().name("slo-compute-", 0).factory())) {
            for (int start = 0; start < runs.size(); start += GROUP_SIZE) {
                int end = Math.min(start + GROUP_SIZE, runs.size());
                compute(pool, runs.subList(start, end), now, backfillUntil, phases);
                if (end < runs.size()) {
                    renewLeases();
                }
            }
        }
        runs.forEach(this::report);
        SloHealth.Slowest slowest = runs.stream().max((a, b) -> Long.compare(a.nanos, b.nanos))
                .map(run -> new SloHealth.Slowest(run.slo.id(), run.slo.projectId(), run.slo.sliKind(), millis(run.nanos)))
                .orElse(null);
        return new SloHealth.Tick(now, millis(System.nanoTime() - started), millis(phases[0]), millis(phases[1]),
                millis(phases[2]), runs.size(), count(runs, run -> run.error != null), count(runs, run -> run.timedOut),
                count(runs, run -> run.full),
                runs.stream().filter(run -> run.computed != null).mapToInt(run -> run.computed.slices().size()).sum(), slowest);
    }

    private static int count(List<Run> runs, Predicate<Run> condition) {
        return (int) runs.stream().filter(condition).count();
    }

    private static double millis(long nanos) {
        return nanos / 1e6;
    }

    private void renewLeases() {
        try {
            shards.renew();
        } catch (RuntimeException e) {
            Log.errorOnSpan("failed to renew SLO shard leases", e);
        }
    }

    /** @param phases the time spent reading, storing and writing snapshots so far */
    private void compute(ExecutorService pool, List<Run> group, Instant now, long backfillUntil, long[] phases) {
        long began = System.nanoTime();
        each(pool, group, run -> {
            run.computed = Computation.of(sloBucketRepository, sliceReader, run.slo, now, Schedule.horizon(run.slo, now),
                    backfillUntil);
            run.timedOut = Run.isTimeout(run.computed.backfillError());
        });
        long read = System.nanoTime();
        try {
            store(group);
        } catch (RuntimeException e) {
            group.stream().filter(run -> run.error == null).forEach(run -> run.failed(e));
        }
        long stored = System.nanoTime();
        each(pool, group, run -> writeSnapshot(run, now));
        phases[0] += read - began;
        phases[1] += stored - read;
        phases[2] += System.nanoTime() - stored;
    }

    @FunctionalInterface
    private interface Step {
        void run(Run run) throws Exception;
    }

    /** Takes a step for everything that has not failed yet, each within the timeout. */
    private void each(ExecutorService pool, List<Run> group, Step step) {
        List<Callable<Void>> work = group.stream().filter(run -> run.error == null).map(run -> Monitoring.inherit(() -> {
            long began = System.nanoTime();
            try {
                ReadDeadline.within(timeout, () -> {
                    step.run(run);
                    return null;
                });
            } catch (Exception e) {
                run.failed(e);
            }
            run.nanos += System.nanoTime() - began;
            return (Void) null;
        })).toList();
        try {
            pool.invokeAll(work);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void store(List<Run> group) {
        List<SloBucketRepository.Slice> batch = new ArrayList<>();
        for (Run run : group) {
            if (run.error != null) {
                continue;
            }
            for (SliBucket slice : run.computed.slices()) {
                batch.add(new SloBucketRepository.Slice(run.slo.projectId(), run.slo.id(), slice));
                if (batch.size() == INSERT_BATCH) {
                    sloBucketRepository.upsert(batch, Instant.now());
                    batch.clear();
                }
            }
        }
        sloBucketRepository.upsert(batch, Instant.now());
    }

    private void writeSnapshot(Run run, Instant now) throws Exception {
        Slo slo = run.slo;
        boolean written = false;
        try {
            WindowSums.Read read = windows.read(slo, run.computed, now);
            run.full = read.full();
            Snapshot snapshot = Snapshot.of(read.sums(), slo.target(), now, run.computed.progress());
            written = db.transaction(() -> sloRepository.updateSnapshot(slo.id(), slo.revision(), snapshot));
            if (written) {
                windows.keep(slo.id(), read.kept());
            }
        } finally {
            if (!written) {
                windows.forget(slo.id());
            }
        }
        if (!written) {
            // Edited meanwhile, which the next tick computes, or deleted: then these slices belong to nothing.
            if (db.transaction(() -> sloRepository.findById(slo.id())).isEmpty()) {
                sloBucketRepository.deleteBySlo(slo.projectId(), slo.id());
            }
        } else if (run.computed.backfillError() != null) {
            throw run.computed.backfillError();
        }
    }

    private void report(Run run) {
        if (run.timedOut) {
            timeouts.incrementAndGet();
        }
        if (run.error == null) {
            computed.incrementAndGet();
            return;
        }
        errors.incrementAndGet();
        String name = "SLO " + run.slo.id() + " (" + run.slo.sliKind() + ")";
        Log.errorOnSpan(run.timedOut ? name + " of project " + run.slo.projectId() + " timed out after " + Strings.duration(timeout)
                : "failed to compute " + name, run.error);
    }

    @Override
    public int instances() {
        return Math.max(1, shards.instances());
    }

    public SloHealth health() {
        SloHealth.Freshness freshness = null;
        try {
            freshness = SloHealth.Freshness.read(db, sloRepository, Instant.now());
        } catch (RuntimeException e) {
            Log.error("failed to load slo health", e);
        }
        SloHealth.Tick last = lastTick;
        long running = tickStarted;
        return new SloHealth(computed.get(), errors.get(), timeouts.get(),
                last == null ? null : Instant.ofEpochSecond(last.at().getEpochSecond()),
                running == 0 ? 0 : (System.nanoTime() - running) / 1e9, shards.owned(), shards.instances(), last, freshness);
    }
}
