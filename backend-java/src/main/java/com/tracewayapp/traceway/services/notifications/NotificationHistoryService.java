package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.notifications.NotificationHistoryRequest;
import com.tracewayapp.traceway.dto.notifications.NotificationHistoryResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.FiredNotification;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.models.notifications.NotificationRuleWithChannel;
import com.tracewayapp.traceway.models.notifications.OutboxDelivery;
import com.tracewayapp.traceway.repositories.telemetry.FiredNotificationRepository;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;

/**
 * What was sent for the rules of a project, and what could not be. An alert never fails because its history cannot be
 * written.
 */
@Service
public class NotificationHistoryService {
    static final String SENT = "sent";
    static final String FAILED = "failed";
    /** The alert joined a page that is still open. */
    static final String DEDUPED = "deduped";

    private final FiredNotificationRepository firedNotificationRepository;

    NotificationHistoryService(FiredNotificationRepository firedNotificationRepository) {
        this.firedNotificationRepository = firedNotificationRepository;
    }

    public PageResponse<NotificationHistoryResponse> list(UUID projectId, NotificationHistoryRequest request) {
        Instant from = time("fromDate", request.fromDate());
        Instant to = time("toDate", request.toDate());
        int page = Math.clamp(request.pagination().page(), 1, Integer.MAX_VALUE);
        FiredNotificationRepository.History found = firedNotificationRepository.findByProject(projectId, page,
                request.pagination().pageSize(), request.search(), from, to);
        return PageResponse.of(found.items().stream().map(NotificationHistoryResponse::of).toList(), request.pagination(),
                found.total());
    }

    private static @Nullable Instant time(String field, String text) {
        try {
            return text.isEmpty() ? null : Json.parseTime(text).toInstant();
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("Invalid " + field + " format");
        }
    }

    void record(NotificationRuleWithChannel rule, NotificationMessage message, String status, String error) {
        insert(entry(rule.projectId(), rule.id(), rule.ruleType(), rule.name(), rule.channelType(), rule.channelName(), message,
                status, error));
    }

    void recordInBackground(NotificationRuleWithChannel rule, NotificationMessage message, String status, String error) {
        inBackground(() -> record(rule, message, status, error));
    }

    /** Writes how a queued alert of a rule ended, in the background. */
    void record(OutboxDelivery delivery, String status, String error) {
        NotificationMessage message;
        try {
            message = RawJson.decode(delivery.message(), NotificationMessage.class);
        } catch (JacksonException e) {
            Log.error("failed to decode outbox message for audit (row=" + delivery.id() + ")", e);
            return;
        }
        inBackground(() -> insert(entry(delivery.projectId(), delivery.ruleId(), message.ruleType(), message.ruleName(),
                delivery.adapterType(), delivery.channelName(), message, status, error)));
    }

    private static void inBackground(Runnable write) {
        Thread.ofVirtual().name("fired-notification").start(write);
    }

    private static FiredNotification entry(UUID projectId, int ruleId, String ruleType, String ruleName, String channelType,
            String channelName, NotificationMessage message, String status, String error) {
        return new FiredNotification(projectId, ruleId, ruleType, ruleName, channelType, channelName, message.severity(),
                storable(message.subject()), storable(message.body()), status, storable(error), message.endpoint(), message.url(),
                Instant.now());
    }

    private static String storable(String text) {
        return text.replace("\0", "");
    }

    private void insert(FiredNotification notification) {
        try {
            firedNotificationRepository.insert(notification);
        } catch (RuntimeException e) {
            Log.error("failed to record fired notification", e);
        }
    }
}
