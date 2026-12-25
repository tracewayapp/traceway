package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import java.util.List;

/**
 * What one evaluation of a polled rule found.
 *
 * @param messages  alerts to send, empty when nothing fired
 * @param recovered the notice that closes an alert the rule had open, or null
 */
record EvalResult(List<NotificationMessage> messages, NotificationMessage recovered) {
    static final EvalResult NOTHING = new EvalResult(List.of(), null);

    static EvalResult fired(NotificationMessage msg) {
        return new EvalResult(List.of(msg), null);
    }

    static EvalResult fired(List<NotificationMessage> messages) {
        return messages.isEmpty() ? NOTHING : new EvalResult(messages, null);
    }

    static EvalResult recovered(NotificationMessage msg) {
        return new EvalResult(List.of(), msg);
    }
}
