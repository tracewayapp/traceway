package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.lifecycle.BackgroundWork;
import com.tracewayapp.traceway.services.outbox.Drain;
import org.springframework.stereotype.Component;

/** Evaluates the alert rules and sends what they queued. */
@Component
class NotificationWork extends BackgroundWork {
    private final Drain drain;
    private final Evaluator evaluator;
    private final Config config;

    NotificationWork(Drain drain, Evaluator evaluator, Config config) {
        this.drain = drain;
        this.evaluator = evaluator;
        this.config = config;
    }

    @Override
    protected void begin() {
        drain.start(config.workers().outboxPoll());
        evaluator.start(config.workers().notificationPoll());
    }

    @Override
    protected void end() {
        evaluator.stop();
        drain.stop();
    }
}
