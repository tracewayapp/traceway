package com.tracewayapp.traceway.services.outbox;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.models.notifications.OutboxDelivery;

/** Takes what {@link Drain} claimed to where it goes. */
public interface OutboxSender {
    /** Makes one attempt; a {@link PermanentException} says that another would fail the same way. */
    void send(String adapterType, RawJson adapterConfig, NotificationMessage message) throws Exception;

    /**
     * Hears how a delivery ended. Must not block.
     *
     * @param status {@code sent} or {@code failed}
     */
    void finished(OutboxDelivery delivery, String status, String error);
}
