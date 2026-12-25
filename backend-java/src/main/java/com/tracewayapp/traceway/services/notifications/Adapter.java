package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.models.notifications.NotificationMessage;

/** One configured way out: email, Slack, a webhook, a phone... */
public interface Adapter {
    /** The config is missing something or malformed; the message is shown in the form. */
    final class InvalidException extends Exception {
        public InvalidException(String message) {
            super(message);
        }
    }

    String type();

    void validate() throws InvalidException;

    /** Delivers or throws; a {@code PermanentException} says that a retry would fail the same way. */
    void send(NotificationMessage msg) throws Exception;
}
