package com.tracewayapp.traceway.services.outbox;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.models.notifications.OutboxDelivery;
import com.tracewayapp.traceway.models.oncall.Page;
import com.tracewayapp.traceway.repositories.transactional.OutboxRepository;
import com.tracewayapp.traceway.repositories.transactional.PageNotificationRepository;
import com.tracewayapp.traceway.repositories.transactional.PageRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** {@code app/outbox}: durable, at-least-once notification sends. {@link Drain} delivers what is queued here. */
@Service
public class Outbox {
    private static final int PROJECT_CANCEL_PAGE_LIMIT = 5000;

    private final OutboxRepository outboxRepository;
    private final PageNotificationRepository pageNotificationRepository;
    private final PageRepository pageRepository;
    private final Db db;
    private final Drain drain;

    Outbox(OutboxRepository outboxRepository, PageNotificationRepository pageNotificationRepository,
            PageRepository pageRepository, Db db, Drain drain) {
        this.outboxRepository = outboxRepository;
        this.pageNotificationRepository = pageNotificationRepository;
        this.pageRepository = pageRepository;
        this.db = db;
        this.drain = drain;
    }

    /**
     * One intended send. {@code adapterConfig} is a snapshot: later edits of the channel or contact method do not affect
     * rows already queued.
     *
     * @param notBefore null sends at once
     */
    public record Delivery(String kind, String adapterType, RawJson adapterConfig, NotificationMessage message,
                           Instant notBefore, String cancelKey, Integer pageNotificationId, Integer ruleId, UUID projectId,
                           String channelName) {}

    /**
     * Inserts a pending row in the caller's transaction, whose commit is the promise that someone will be notified. Call
     * {@link Drain#wake} after it.
     */
    public int enqueue(Delivery d) {
        Instant now = Instant.now();
        RawJson config = d.adapterConfig == null || d.adapterConfig.text().isEmpty() ? RawJson.EMPTY_OBJECT : d.adapterConfig;
        return outboxRepository.enqueue(new OutboxDelivery(0, d.kind, OutboxDelivery.PENDING, d.adapterType, config,
                RawJson.of(d.message), 0, d.notBefore == null ? now : d.notBefore, null, d.cancelKey, d.pageNotificationId,
                d.ruleId, d.projectId, d.channelName, "", now, null));
    }

    /**
     * Cancels every queued row under the key and mirrors it to the linked page notifications. A send in flight may still
     * arrive once, but the row stays cancelled.
     */
    public void cancelByKey(String cancelKey) {
        Instant now = Instant.now();
        List<OutboxDelivery> rows = outboxRepository.findCancellable(cancelKey);
        // notification_outbox first, as the drain finalizes: the other order can deadlock against it on PostgreSQL.
        outboxRepository.cancelByKey(cancelKey, now);
        for (OutboxDelivery row : rows) {
            if (row.pageNotificationId() != null) {
                pageNotificationRepository.markCancelled(row.pageNotificationId(), now);
            }
        }
    }

    public static String pageCancelKey(int pageId) {
        return "page:" + pageId;
    }

    /** Scopes a contact method's verification sends, so a new code supersedes the one before it. */
    public static String verificationCancelKey(int methodId) {
        return "verify:" + methodId;
    }

    /** Cancels everything queued for a project that is about to be deleted. */
    public void cancelForProject(UUID projectId) {
        for (Page page : pageRepository.findByProject(projectId, "", PROJECT_CANCEL_PAGE_LIMIT, 0)) {
            cancelByKey(pageCancelKey(page.id()));
        }
        outboxRepository.cancelByProject(projectId, Instant.now());
    }

    /** The {@code outbox} object of {@code /api/health/deep}. */
    public record HealthStats(int pending, int sending, long oldestPendingAgeSec, int failedRows, long sentTotal,
                              long terminalFailuresTotal) {}

    /** The age counts from when a row became due, so a delivery scheduled ahead does not look stuck. */
    public HealthStats healthSnapshot() {
        return db.transaction(() -> {
            OutboxRepository.Counts counts = outboxRepository.countsForHealth();
            Optional<OutboxDelivery> oldest = outboxRepository.oldestPending();
            long age = oldest.map(o -> Math.max(0, Duration.between(o.nextAttemptAt(), Instant.now()).toSeconds())).orElse(0L);
            return new HealthStats(counts.pending(), counts.sending(), age, counts.failed(), drain.sent.get(),
                    drain.terminalFailures.get());
        });
    }
}
