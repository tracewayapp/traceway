package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.models.notifications.NotificationChannel;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.models.notifications.NotificationRuleWithChannel;
import java.util.ArrayList;
import java.util.List;

/** Alerts of one rule whose page or outbox row commits together with the state that will later close them. */
final class RuleDelivery {
    private record PageOutcome(NotificationMessage message, String status) {}

    private final RuleDeliveries services;
    final NotificationRuleWithChannel rule;
    private final List<PageOutcome> pages = new ArrayList<>();

    RuleDelivery(RuleDeliveries services, NotificationRuleWithChannel rule) {
        this.services = services;
        this.rule = rule;
    }

    void persist(NotificationChannel channel, NotificationMessage message) throws Exception {
        if (!channel.opensPages()) {
            services.dispatch.enqueue(rule, channel, message);
            return;
        }
        boolean opened = services.pager.applyRulePage(channel.config(), rule, message);
        if (!message.recovered()) {
            pages.add(new PageOutcome(message, opened ? NotificationHistoryService.SENT : NotificationHistoryService.DEDUPED));
        }
    }

    void afterCommit() {
        if (!rule.opensPages()) {
            services.drain.wake();
            return;
        }
        services.escalator.wake();
        for (PageOutcome page : pages) {
            services.notificationHistoryService.record(rule, page.message, page.status, "");
        }
    }
}
