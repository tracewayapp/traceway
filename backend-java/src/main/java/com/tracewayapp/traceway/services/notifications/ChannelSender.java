package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.models.notifications.OutboxDelivery;
import com.tracewayapp.traceway.services.outbox.OutboxSender;
import org.springframework.stereotype.Component;

/** Sends what the outbox queued through the adapter of its channel or contact method. */
@Component
class ChannelSender implements OutboxSender {
    private final Adapters adapters;
    private final NotificationHistoryService notificationHistoryService;

    ChannelSender(Adapters adapters, NotificationHistoryService notificationHistoryService) {
        this.adapters = adapters;
        this.notificationHistoryService = notificationHistoryService;
    }

    @Override
    public void send(String adapterType, RawJson adapterConfig, NotificationMessage message) throws Exception {
        adapters.create(adapterType, adapterConfig).send(message);
    }

    /** Pages are not alerts of a rule: their deliveries are logged in {@code page_notifications}. */
    @Override
    public void finished(OutboxDelivery delivery, String status, String error) {
        if (delivery.kind().equals(OutboxDelivery.KIND_RULE) && delivery.ruleId() != null && delivery.projectId() != null) {
            notificationHistoryService.record(delivery, status, error);
        }
    }
}
