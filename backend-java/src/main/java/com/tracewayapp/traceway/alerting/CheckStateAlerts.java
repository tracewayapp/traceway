package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationChannel;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationRuleWithChannel;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.jdbi.v3.core.Handle;

/**
 * {@code check_state.go}: schedules every {@code check_down} rule inside the transaction that records a monitor's
 * transition. A rule that cannot be scheduled fails before it writes anything, so it is skipped and recorded as a failed
 * notification after the commit: one broken rule neither holds back the monitor nor silences the others. Only the main
 * database failing makes this throw, and then the run is retried.
 *
 * <p>There is no cooldown: a transition happens once per outage edge. A snooze mutes notices, but never the resolve of the
 * page an outage opened.
 */
final class CheckStateAlerts {
    private CheckStateAlerts() {}

    private record Failure(NotificationRuleWithChannel rule, NotificationMessage msg, Exception error) {}

    static Runnable persist(Handle tx, CheckAlerts.Transition transition) throws Exception {
        Instant now = Instant.now();
        Project project = null;
        List<RuleDelivery> deliveries = new ArrayList<>();
        List<Failure> failures = new ArrayList<>();
        for (NotificationRuleWithChannel rule : NotificationRuleRepository.get().findEnabledEventRules(tx, transition.projectId())) {
            if (!rule.ruleType().equals("check_down")) {
                continue;
            }
            boolean resolvesPage = transition.recovered() && rule.channelType().equals(Dispatch.ESCALATION);
            if (rule.snoozed(now) && !resolvesPage) {
                continue;
            }
            if (project == null) {
                project = ProjectRepository.get().findById(tx, transition.projectId()).orElseThrow(() -> new IllegalStateException(
                        "monitor " + transition.checkId() + " belongs to missing project " + transition.projectId()));
            }
            NotificationMessage msg = Dispatch.prepare(rule, transition.recovered()
                    ? Messages.checkRecovered(transition, project.name()) : Messages.checkDown(transition, project.name()));
            NotificationChannel channel = NotificationChannelRepository.get().findById(tx, rule.channelId()).orElse(null);
            // A channel disabled since the rules were read stops new notices, but an outage's page must still close.
            if (channel == null || (!channel.enabled() && !resolvesPage)) {
                continue;
            }
            RuleDelivery delivery = new RuleDelivery(rule);
            try {
                delivery.persist(tx, channel, msg);
            } catch (Exception e) {
                // Committing Up while the page stays open would keep paging for a monitor that recovered.
                if (resolvesPage) {
                    throw new Exception("resolve the page of rule " + rule.id() + ": " + Dispatch.message(e), e);
                }
                failures.add(new Failure(rule, msg, e));
                continue;
            }
            deliveries.add(delivery);
        }
        return () -> {
            deliveries.forEach(RuleDelivery::afterCommit);
            for (Failure f : failures) {
                Dispatch.record(f.rule, f.msg, "failed", Dispatch.message(f.error));
                Log.error("monitor " + transition.checkId() + " alert for rule " + f.rule.id() + " was not scheduled", f.error);
            }
        };
    }
}
