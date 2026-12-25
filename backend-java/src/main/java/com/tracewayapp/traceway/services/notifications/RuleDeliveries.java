package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.models.notifications.NotificationRuleWithChannel;
import com.tracewayapp.traceway.services.oncall.Escalator;
import com.tracewayapp.traceway.services.oncall.Pager;
import com.tracewayapp.traceway.services.outbox.Drain;
import org.springframework.stereotype.Component;

/** Starts a {@link RuleDelivery}. */
@Component
class RuleDeliveries {
    final Dispatch dispatch;
    final Drain drain;
    final Escalator escalator;
    final Pager pager;
    final NotificationHistoryService notificationHistoryService;

    RuleDeliveries(Dispatch dispatch, Drain drain, Escalator escalator, Pager pager,
            NotificationHistoryService notificationHistoryService) {
        this.dispatch = dispatch;
        this.drain = drain;
        this.escalator = escalator;
        this.pager = pager;
        this.notificationHistoryService = notificationHistoryService;
    }

    RuleDelivery of(NotificationRuleWithChannel rule) {
        return new RuleDelivery(this, rule);
    }
}
