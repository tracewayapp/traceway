package com.tracewayapp.traceway.services.outbox;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.models.notifications.OutboxDelivery;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.transactional.OutboxRepository;
import com.tracewayapp.traceway.repositories.transactional.PageNotificationRepository;
import com.tracewayapp.traceway.util.Worker;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;

/**
 * The outbox worker: claims due rows in one transaction, delivers after its commit, finalizes each row in a small
 * transaction of its own. All state lives in {@code notification_outbox}, so a crash at any point is recovered: unclaimed
 * rows stay due, stale sending rows are reclaimed, and the guarded status changes let a cancel win every race.
 */
@Service
public class Drain {
    private static final int ADVISORY_LOCK = 824737003;
    private static final int BATCH = 50;
    private static final int CONCURRENCY = 8;
    static final Duration SEND_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration ABANDON_GRACE = Duration.ofSeconds(5);
    private static final Duration STALE_SENDING = Duration.ofMinutes(5);
    static final int MAX_ATTEMPTS = 5;
    private static final int[] BACKOFF_MINUTES = {1, 5, 15, 60};

    private final OutboxRepository outboxRepository;
    private final Db db;
    private final PageNotificationRepository pageNotificationRepository;
    private final OutboxSender sender;
    final AtomicLong sent = new AtomicLong();
    final AtomicLong terminalFailures = new AtomicLong();

    private final Worker worker = new Worker("outbox.drain",
            () -> Monitoring.runTask("outbox.drain", () -> drainOnce(Instant.now())));

    Drain(OutboxRepository outboxRepository, Db db, PageNotificationRepository pageNotificationRepository,
            OutboxSender sender) {
        this.outboxRepository = outboxRepository;
        this.db = db;
        this.pageNotificationRepository = pageNotificationRepository;
        this.sender = sender;
    }

    public void start(Duration poll) {
        worker.start(poll);
    }

    public void stop() {
        worker.stop();
    }

    /** Sends what was just queued now instead of at the next poll. */
    public void wake() {
        worker.wake();
    }

    /** One tick; tests drive it with a time of their own. */
    public void drainOnce(Instant now) {
        int[] due = new int[1];
        List<OutboxDelivery> claimed;
        try {
            claimed = db.transaction(() -> {
                db.lockForTransaction(ADVISORY_LOCK);
                outboxRepository.reclaimStaleSending(now.minus(STALE_SENDING), now);
                List<OutboxDelivery> won = new ArrayList<>();
                for (OutboxDelivery row : outboxRepository.findDue(now, BATCH)) {
                    due[0]++;
                    if (outboxRepository.markSending(row.id(), now)) {
                        won.add(row.claimed());
                    }
                }
                return won;
            });
        } catch (RuntimeException e) {
            Log.errorOnSpan("outbox drain tick failed", e);
            return;
        }
        if (due[0] == 0) {
            Monitoring.skipTask();
            return;
        }
        Semaphore slots = new Semaphore(CONCURRENCY);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (OutboxDelivery row : claimed) {
                slots.acquireUninterruptibly();
                pool.submit(Monitoring.inherit(() -> {
                    try {
                        send(row);
                    } catch (RuntimeException | Error e) {
                        Log.error("outbox delivery " + row.id() + " panicked", e);
                    } finally {
                        slots.release();
                    }
                }));
            }
        }
        if (due[0] == BATCH) {
            // A full batch means more rows may already be due.
            wake();
        }
    }

    private void send(OutboxDelivery row) {
        NotificationMessage msg;
        try {
            msg = RawJson.decode(row.message(), NotificationMessage.class);
        } catch (JacksonException e) {
            // Retrying cannot fix an unreadable payload.
            terminal(row, "unreadable message payload: " + e.getMessage());
            return;
        }
        Exception failure = null;
        try {
            attempt(row, msg);
        } catch (Exception e) {
            failure = e;
        }
        if (failure == null) {
            sent(row);
        } else if (row.attempts() >= MAX_ATTEMPTS || failure instanceof PermanentException) {
            terminal(row, text(failure));
        } else {
            retry(row, failure);
        }
    }

    private static String text(Exception e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    /** Bounds one attempt in time: an adapter past its deadline is abandoned and the row retries. */
    private void attempt(OutboxDelivery row, NotificationMessage msg) throws Exception {
        CompletableFuture<Exception> done = new CompletableFuture<>();
        Thread thread = Thread.ofVirtual().name("outbox-send-" + row.id()).start(Monitoring.inherit(() -> {
            try {
                sender.send(row.adapterType(), row.adapterConfig(), msg);
                done.complete(null);
            } catch (RuntimeException | Error e) {
                done.complete(new Exception("adapter \"" + row.adapterType() + "\" panicked: " + e.getMessage()));
            } catch (Exception e) {
                done.complete(e);
            }
        }));
        Exception failure;
        try {
            failure = done.get(SEND_TIMEOUT.plus(ABANDON_GRACE).toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            thread.interrupt();
            throw new Exception("adapter \"" + row.adapterType() + "\" ignored its 30s deadline and was abandoned");
        } catch (ExecutionException e) {
            throw new IllegalStateException(e);
        }
        if (failure != null) {
            throw failure;
        }
    }

    private void sent(OutboxDelivery row) {
        Instant now = Instant.now();
        boolean finalized;
        try {
            finalized = db.transaction(() -> {
                // False is a cancel that won while the send was in flight; it already mirrored the page notification.
                if (!outboxRepository.markSent(row.id(), now)) {
                    return false;
                }
                if (row.pageNotificationId() != null) {
                    pageNotificationRepository.markSent(row.pageNotificationId(), now);
                }
                return true;
            });
        } catch (RuntimeException e) {
            Log.errorOnSpan("failed to finalize outbox row " + row.id(), e);
            return;
        }
        if (finalized) {
            sent.incrementAndGet();
            sender.finished(row, OutboxDelivery.SENT, "");
        }
    }

    private void retry(OutboxDelivery row, Exception failure) {
        Instant now = Instant.now();
        int wait = BACKOFF_MINUTES[Math.clamp(row.attempts() - 1, 0, BACKOFF_MINUTES.length - 1)];
        Instant next = now.plus(Duration.ofMinutes(wait));
        try {
            db.transaction(() -> outboxRepository.markFailed(row.id(), text(failure), next, now));
        } catch (RuntimeException e) {
            Log.errorOnSpan("failed to finalize outbox row " + row.id(), e);
            return;
        }
        // A failure must be visible before it turns terminal.
        Log.errorOnSpan("outbox delivery " + row.id() + " (" + row.kind() + " via " + row.adapterType() + ") attempt "
                + row.attempts() + " failed, will retry", failure);
    }

    private void terminal(OutboxDelivery row, String error) {
        Instant now = Instant.now();
        boolean finalized;
        try {
            finalized = db.transaction(() -> {
                if (!outboxRepository.markFailed(row.id(), error, null, now)) {
                    return false;
                }
                if (row.pageNotificationId() != null) {
                    pageNotificationRepository.markFailed(row.pageNotificationId(), error, now);
                }
                return true;
            });
        } catch (RuntimeException e) {
            Log.errorOnSpan("failed to finalize outbox row " + row.id(), e);
            return;
        }
        if (!finalized) {
            return;
        }
        terminalFailures.incrementAndGet();
        Log.errorOnSpan("outbox delivery " + row.id() + " (" + row.kind() + " via " + row.adapterType()
                + ") permanently failed after " + row.attempts() + " attempts: " + error, null);
        sender.finished(row, OutboxDelivery.FAILED, error);
    }
}
