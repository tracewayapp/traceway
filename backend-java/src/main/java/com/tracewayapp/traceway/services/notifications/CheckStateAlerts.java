package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.models.notifications.NotificationChannel;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.models.notifications.NotificationRuleWithChannel;
import com.tracewayapp.traceway.models.notifications.RuleType;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.transactional.NotificationChannelRepository;
import com.tracewayapp.traceway.repositories.transactional.NotificationRuleRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * Schedules every {@code check_down} rule inside the transaction that records a monitor's transition. A rule that cannot be
 * scheduled fails before it writes anything, so it is skipped and recorded as a failed notification after the commit: one
 * broken rule neither holds back the monitor nor silences the others. Only the main database failing makes this throw, and
 * then the run is retried.
 *
 * <p>There is no cooldown: a transition happens once per outage edge. A snooze mutes notices, but never the resolve of the
 * page an outage opened.
 */
@Service
class CheckStateAlerts {
    private final NotificationRuleRepository notificationRuleRepository;
    private final ProjectRepository projectRepository;
    private final NotificationChannelRepository notificationChannelRepository;
    private final Dispatch dispatch;
    private final RuleDeliveries ruleDeliveries;
    private final NotificationHistoryService notificationHistoryService;

    CheckStateAlerts(NotificationRuleRepository notificationRuleRepository, ProjectRepository projectRepository,
            NotificationChannelRepository notificationChannelRepository, Dispatch dispatch, RuleDeliveries ruleDeliveries,
            NotificationHistoryService notificationHistoryService) {
        this.notificationRuleRepository = notificationRuleRepository;
        this.projectRepository = projectRepository;
        this.notificationChannelRepository = notificationChannelRepository;
        this.dispatch = dispatch;
        this.ruleDeliveries = ruleDeliveries;
        this.notificationHistoryService = notificationHistoryService;
    }

    private record Failure(NotificationRuleWithChannel rule, NotificationMessage msg, Exception error) {}

    Runnable persist(CheckAlerts.Transition transition) throws Exception {
        Instant now = Instant.now();
        Project project = null;
        List<RuleDelivery> deliveries = new ArrayList<>();
        List<Failure> failures = new ArrayList<>();
        for (NotificationRuleWithChannel rule : notificationRuleRepository.findEnabledEventRules(transition.projectId())) {
            if (!rule.ruleType().equals(RuleType.CHECK_DOWN)) {
                continue;
            }
            boolean resolvesPage = transition.recovered() && rule.opensPages();
            if (rule.snoozed(now) && !resolvesPage) {
                continue;
            }
            if (project == null) {
                project = projectRepository.findById(transition.projectId()).orElseThrow(() -> new IllegalStateException(
                        "monitor " + transition.checkId() + " belongs to missing project " + transition.projectId()));
            }
            NotificationMessage msg = dispatch.prepare(rule, transition.recovered()
                    ? Messages.checkRecovered(transition, project.name()) : Messages.checkDown(transition, project.name()));
            NotificationChannel channel = notificationChannelRepository.findById(rule.channelId()).orElse(null);
            // A channel disabled since the rules were read stops new notices, but an outage's page must still close.
            if (channel == null || (!channel.enabled() && !resolvesPage)) {
                continue;
            }
            RuleDelivery delivery = ruleDeliveries.of(rule);
            try {
                delivery.persist(channel, msg);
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
                notificationHistoryService.record(f.rule, f.msg, NotificationHistoryService.FAILED, Dispatch.message(f.error));
                Log.error("monitor " + transition.checkId() + " alert for rule " + f.rule.id() + " was not scheduled", f.error);
            }
        };
    }
}
