package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import java.util.List;
import java.util.function.Consumer;

/**
 * What one evaluation of a polled rule found.
 *
 * @param messages    alerts to send, empty when nothing fired
 * @param recovered   the notice that closes an alert the rule had open, or null
 * @param unscheduled forgets an alert that could not be scheduled, so that the next evaluation finds it again
 */
record EvalResult(List<NotificationMessage> messages, NotificationMessage recovered, Consumer<NotificationMessage> unscheduled) {
    static final EvalResult NOTHING = new EvalResult(List.of(), null, _ -> { });

    static EvalResult fired(NotificationMessage msg) {
        return fired(List.of(msg));
    }

    static EvalResult fired(List<NotificationMessage> messages) {
        return messages.isEmpty() ? NOTHING : new EvalResult(messages, null, NOTHING.unscheduled);
    }

    static EvalResult recovered(NotificationMessage msg) {
        return new EvalResult(List.of(), msg, NOTHING.unscheduled);
    }

    EvalResult ifUnscheduled(Consumer<NotificationMessage> forget) {
        return new EvalResult(messages, recovered, forget);
    }
}
