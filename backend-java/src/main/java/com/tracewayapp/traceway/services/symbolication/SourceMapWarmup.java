package com.tracewayapp.traceway.services.symbolication;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.services.symbolication.cache.ArtifactCache;
import com.tracewayapp.traceway.storage.ObjectStore;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Builds the artifacts of uploaded source maps ahead of the first error that needs them. */
final class SourceMapWarmup {
    private static final int WORKERS = 2;
    /** One build of an app that splits its code uploads a few hundred files at once. Only keys wait here. */
    static final int QUEUE = 2048;
    private static final long REPORT_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);

    private final ArtifactCache cache;
    private final SymbolFiles files;
    private final Consumer<SourceMapFiles> work;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(WORKERS, WORKERS, 1, TimeUnit.MINUTES,
            new LinkedBlockingQueue<>(QUEUE), Thread.ofPlatform().daemon().name("source-map-warmup-", 0).factory());
    private final Set<SourceMapFiles> pending = new HashSet<>();
    private int accepting;
    private int running;
    private long dropped;
    private long reportedAt = System.nanoTime() - REPORT_INTERVAL_NANOS;

    SourceMapWarmup(ArtifactCache cache, SymbolFiles files) {
        this(cache, files, upload -> build(cache, files, upload));
    }

    /** @param work replaces the building (tests) */
    SourceMapWarmup(ArtifactCache cache, SymbolFiles files, Consumer<SourceMapFiles> work) {
        this.cache = cache;
        this.files = files;
        this.work = work;
        workers.allowCoreThreadTimeOut(true);
    }

    /** Drops the artifacts of the files and has new ones built. Returns at once. */
    void uploaded(UUID projectId, List<String> names) {
        synchronized (this) {
            accepting++;
        }
        Thread.ofVirtual().name("source-map-uploaded").start(() -> {
            try {
                replace(projectId, names);
            } catch (RuntimeException e) {
                Log.error("tw generation: failed for project " + projectId, e);
            } finally {
                synchronized (this) {
                    accepting--;
                }
            }
        });
    }

    void replace(UUID projectId, List<String> names) {
        Set<SourceMapFiles> uploads = new LinkedHashSet<>();
        names.forEach(name -> uploads.add(SourceMapFiles.ofUpload(projectId, name)));
        for (SourceMapFiles upload : uploads) {
            try {
                files.delete(upload.artifact());
            } catch (IOException e) {
                Log.error("tw generation: failed to delete stale tw artifact (key=" + upload.artifact() + ")", e);
            }
            cache.invalidate(upload.artifact());
            enqueue(projectId, upload);
        }
    }

    /** @return false when it waits already, or when too many do */
    synchronized boolean enqueue(UUID projectId, SourceMapFiles upload) {
        if (!pending.add(upload)) {
            return false;
        }
        try {
            workers.execute(() -> run(upload));
            return true;
        } catch (RejectedExecutionException e) {
            pending.remove(upload);
            dropped++;
            reportDrop(projectId);
            return false;
        }
    }

    /** The message is part of the issue it becomes, so it must not name the file: every drop would open a new one. */
    private void reportDrop(UUID projectId) {
        if (System.nanoTime() - reportedAt >= REPORT_INTERVAL_NANOS && !workers.isShutdown()) {
            reportedAt = System.nanoTime();
            Log.error("tw generation: warm-up queue full (" + QUEUE + " jobs), dropped warm-ups of project " + projectId
                    + "; the artifacts will be built on first lookup", null);
        }
    }

    private void run(SourceMapFiles upload) {
        synchronized (this) {
            pending.remove(upload);
            running++;
        }
        try {
            work.accept(upload);
        } catch (RuntimeException e) {
            Log.error("tw generation: failed to warm resolver (key=" + upload.map() + ")", e);
        } finally {
            synchronized (this) {
                running--;
            }
        }
    }

    private static void build(ArtifactCache cache, SymbolFiles files, SourceMapFiles upload) {
        try (Arena arena = Arena.ofConfined()) {
            cache.get(upload.artifact(), arena, upload.loader(files));
        } catch (ObjectStore.NotFoundException e) {
            // A bundle that was uploaded without its map.
        } catch (IOException e) {
            Log.error("tw generation: failed to warm resolver (key=" + upload.map() + ")", e);
        }
    }

    /** Uploads whose artifacts are not all built yet. */
    synchronized int backlog() {
        return accepting + pending.size() + running;
    }

    synchronized long dropped() {
        return dropped;
    }

    /** What still waits is built on the first lookup. */
    void stop() {
        workers.shutdownNow();
    }
}
