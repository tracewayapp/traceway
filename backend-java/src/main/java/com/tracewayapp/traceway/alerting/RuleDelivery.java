package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationChannel;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationRuleWithChannel;
import com.tracewayapp.traceway.oncall.Escalator;
import com.tracewayapp.traceway.oncall.Pager;
import com.tracewayapp.traceway.outbox.Drain;
import java.util.ArrayList;
import java.util.List;
import org.jdbi.v3.core.Handle;

/** Alerts of one rule whose page or outbox row commits together with the state that will later close them. */
final class RuleDelivery {
    private record PageOutcome(NotificationMessage message, String status) {}

    private final Dispatch dispatch;
    private final Drain drain;
    private final Escalator escalator;
    private final Pager pager;
    final NotificationRuleWithChannel rule;
    private final List<PageOutcome> pages = new ArrayList<>();

    RuleDelivery(Dispatch dispatch, Drain drain, Escalator escalator, Pager pager, NotificationRuleWithChannel rule) {
        this.dispatch = dispatch;
        this.drain = drain;
        this.escalator = escalator;
        this.pager = pager;
        this.rule = rule;
    }

    void persist(Handle tx, NotificationChannel channel, NotificationMessage msg) throws Exception {
        if (!channel.channelType().equals(Dispatch.ESCALATION)) {
            dispatch.enqueue(tx, rule, channel, msg);
            return;
        }
        boolean opened = pager.applyRulePage(tx, channel.config(), rule, msg);
        if (!msg.recovered()) {
            pages.add(new PageOutcome(msg, opened ? "sent" : "deduped"));
        }
    }

    void afterCommit() {
        if (!rule.channelType().equals(Dispatch.ESCALATION)) {
            drain.wake();
            return;
        }
        escalator.wake();
        for (PageOutcome page : pages) {
            dispatch.record(rule, page.message, page.status, "");
        }
    }
}
