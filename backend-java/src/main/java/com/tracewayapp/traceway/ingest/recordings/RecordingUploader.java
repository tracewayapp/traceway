package com.tracewayapp.traceway.ingest.recordings;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.ingest.IngestMetrics;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.telemetry.model.SessionRecording;
import com.tracewayapp.traceway.telemetry.store.SessionRecordingRepository;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Writes replay segments to the object store off the request path. The queue is bounded and drops the newest segment when it
 * is full, so a burst of uploads can neither pile up in memory nor saturate the store.
 */
public final class RecordingUploader {
    static final int DEFAULT_WORKERS = 32;
    static final int DEFAULT_QUEUE = 2048;
    private static final int BATCH_ROWS = 1000;
    private static final Duration BATCH_WAIT = Duration.ofSeconds(2);
    private static final Duration METRICS_INTERVAL = Duration.ofSeconds(10);
    private static final long DROP_REPORT_NANOS = Duration.ofMinutes(1).toNanos();
    private static final Duration POLL = Duration.ofMillis(200);

    /** Where a segment's file goes. */
    @FunctionalInterface
    interface Files {
        void write(String key, byte[] data) throws IOException;
    }

    private static volatile RecordingUploader running;

    private final int workers;
    private final BlockingQueue<RecordingJob> jobs;
    private final BlockingQueue<SessionRecording> rows = new ArrayBlockingQueue<>(BATCH_ROWS);
    private final Files files;
    private final Consumer<List<SessionRecording>> table;
    private final List<Thread> uploaders = new ArrayList<>();
    private Thread batcher;
    private Thread reporter;

    private volatile boolean closed;
    private volatile boolean uploadsDone;

    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicLong uploaded = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private long lastDropReport = System.nanoTime() - DROP_REPORT_NANOS;
    private long droppedSinceReport;

    RecordingUploader(int workers, int queueSize, Files files, Consumer<List<SessionRecording>> table) {
        this.workers = workers;
        this.jobs = new ArrayBlockingQueue<>(queueSize);
        this.files = files;
        this.table = table;
    }

    /** Starts the uploader of this process, sized by {@code SESSION_RECORDING_UPLOAD_WORKERS} and {@code _QUEUE_SIZE}. */
    public static synchronized void start(Config config) {
        if (running != null) {
            return;
        }
        int workers = setting(config.sessionRecordingUploadWorkers, 0, DEFAULT_WORKERS);
        int queueSize = setting(config.sessionRecordingUploadQueueSize, 1, DEFAULT_QUEUE);
        RecordingUploader uploader = new RecordingUploader(workers, queueSize, (key, data) -> ObjectStore.get().write(key, data),
                batch -> SessionRecordingRepository.get().insert(batch));
        uploader.start();
        running = uploader;
        if (workers == 0) {
            Log.logf("Session recording uploader disabled (SESSION_RECORDING_UPLOAD_WORKERS=0); segments will be dropped");
        } else {
            Log.logf("Started session recording uploader (workers=%d, queue=%d)", workers, queueSize);
        }
    }

    static int setting(String text, int least, int missing) {
        try {
            int value = Integer.parseInt(text.trim());
            return value < least ? missing : value;
        } catch (NumberFormatException e) {
            return missing;
        }
    }

    public static void enqueue(List<RecordingJob> segments) {
        RecordingUploader uploader = running;
        if (uploader != null) {
            segments.forEach(uploader::add);
        }
    }

    /** Takes no more segments, and returns once the accepted ones and their rows are stored. */
    public static void drain() {
        RecordingUploader uploader = running;
        if (uploader != null) {
            uploader.close();
        }
    }

    void start() {
        for (int i = 0; i < workers; i++) {
            uploaders.add(Thread.ofVirtual().name("recording-upload-" + i).start(this::upload));
        }
        batcher = Thread.ofVirtual().name("recording-rows").start(this::insertRows);
        reporter = Thread.ofVirtual().name("recording-metrics").start(this::report);
    }

    void add(RecordingJob job) {
        boolean full;
        synchronized (jobs) {
            // Under the lock close() takes, so a segment is never queued behind the last worker.
            if (closed || workers == 0) {
                dropped.incrementAndGet();
                return;
            }
            full = !jobs.offer(job);
        }
        if (full) {
            dropped.incrementAndGet();
            reportDrop();
        }
    }

    private synchronized void reportDrop() {
        droppedSinceReport++;
        long now = System.nanoTime();
        if (now - lastDropReport < DROP_REPORT_NANOS) {
            return;
        }
        int capacity = jobs.size() + jobs.remainingCapacity();
        Log.error("session recording uploader", new IllegalStateException("session recording uploader dropped " + droppedSinceReport
                + " segments due to full queue (cap=" + capacity + ")"));
        droppedSinceReport = 0;
        lastDropReport = now;
    }

    void close() {
        synchronized (jobs) {
            closed = true;
        }
        try {
            for (Thread uploader : uploaders) {
                uploader.join();
            }
            uploadsDone = true;
            batcher.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        reporter.interrupt();
    }

    private void upload() {
        try {
            while (true) {
                RecordingJob job = jobs.poll(POLL.toMillis(), TimeUnit.MILLISECONDS);
                if (job != null) {
                    upload(job);
                } else if (closed && jobs.isEmpty()) {
                    return;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void upload(RecordingJob job) throws InterruptedException {
        inFlight.incrementAndGet();
        try {
            files.write(job.row().filePath(), job.body());
            uploaded.incrementAndGet();
            rows.put(job.row());
        } catch (IOException | RuntimeException e) {
            failed.incrementAndGet();
            Log.error("failed to write session recording (key=" + job.row().filePath() + ")", e);
        } finally {
            inFlight.decrementAndGet();
        }
    }

    /** Collects rows for a moment, because a store of telemetry wants few large inserts. */
    private void insertRows() {
        List<SessionRecording> batch = new ArrayList<>();
        long due = 0;
        try {
            while (true) {
                long wait = batch.isEmpty() ? POLL.toNanos() : Math.min(POLL.toNanos(), due - System.nanoTime());
                SessionRecording row = rows.poll(Math.max(0, wait), TimeUnit.NANOSECONDS);
                if (row != null) {
                    if (batch.isEmpty()) {
                        due = System.nanoTime() + BATCH_WAIT.toNanos();
                    }
                    batch.add(row);
                }
                boolean last = uploadsDone && rows.isEmpty();
                if (!batch.isEmpty() && (last || batch.size() >= BATCH_ROWS || System.nanoTime() >= due)) {
                    insert(batch);
                    batch = new ArrayList<>();
                }
                if (last) {
                    return;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void insert(List<SessionRecording> batch) {
        try {
            table.accept(batch);
        } catch (RuntimeException e) {
            failed.addAndGet(batch.size());
            Log.error("failed to insert batch of " + batch.size() + " session recording rows", e);
        }
    }

    private void report() {
        long lastUploaded = 0;
        long lastDropped = 0;
        long lastFailed = 0;
        try {
            while (true) {
                Thread.sleep(METRICS_INTERVAL);
                long nowUploaded = uploaded.get();
                long nowDropped = dropped.get();
                long nowFailed = failed.get();
                IngestMetrics.get().recordingUploads(new IngestMetrics.Uploads(jobs.size(), inFlight.get(),
                        nowUploaded - lastUploaded, nowDropped - lastDropped, nowFailed - lastFailed));
                lastUploaded = nowUploaded;
                lastDropped = nowDropped;
                lastFailed = nowFailed;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
