package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.models.notifications.NotificationChannel;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.models.notifications.NotificationRuleWithChannel;
import com.tracewayapp.traceway.models.notifications.OutboxDelivery;
import com.tracewayapp.traceway.repositories.transactional.NotificationChannelRepository;
import com.tracewayapp.traceway.services.oncall.Pager;
import com.tracewayapp.traceway.services.outbox.Drain;
import com.tracewayapp.traceway.services.outbox.Outbox;
import com.tracewayapp.traceway.util.Uuids;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Turns a rule's message into a durable commitment: an on-call page, or an outbox row for the drain worker. */
@Service
public class Dispatch {
    private final NotificationChannelRepository notificationChannelRepository;
    private final Cooldowns cooldowns;
    private final AlertListeners alertListeners;
    private final NotificationHistoryService notificationHistoryService;
    private final Db db;
    private final Drain drain;
    private final Messages messages;
    private final Outbox outbox;
    private final Pager pager;

    Dispatch(NotificationChannelRepository notificationChannelRepository, Cooldowns cooldowns, AlertListeners alertListeners,
            NotificationHistoryService notificationHistoryService, Db db, Drain drain, Messages messages, Outbox outbox,
            Pager pager) {
        this.notificationChannelRepository = notificationChannelRepository;
        this.cooldowns = cooldowns;
        this.alertListeners = alertListeners;
        this.notificationHistoryService = notificationHistoryService;
        this.db = db;
        this.drain = drain;
        this.messages = messages;
        this.outbox = outbox;
        this.pager = pager;
    }

    /**
     * Commits the notification without any network I/O; true once it is persisted. The cooldown starts here, so a rule
     * cannot fire again while the outbox is still retrying.
     */
    boolean dispatch(NotificationRuleWithChannel rule, NotificationMessage raw) {
        NotificationMessage msg = prepare(rule, raw);
        NotificationChannel channel;
        try {
            channel = db.transaction(() -> notificationChannelRepository.findById(rule.channelId())).orElse(null);
        } catch (RuntimeException e) {
            channel = null;
        }
        if (channel == null) {
            notificationHistoryService.recordInBackground(rule, msg, NotificationHistoryService.FAILED, "failed to load channel");
            return false;
        }
        if (channel.opensPages()) {
            boolean opened;
            try {
                opened = pager.openPage(channel.config(), rule, msg);
            } catch (Exception e) {
                notificationHistoryService.recordInBackground(rule, msg, NotificationHistoryService.FAILED, message(e));
                Log.error("failed to open page (rule=" + rule.id() + ")", e);
                return false;
            }
            cooldowns.recordFire(rule.id());
            notificationHistoryService.recordInBackground(rule, msg,
                    opened ? NotificationHistoryService.SENT : NotificationHistoryService.DEDUPED, "");
            return true;
        }
        NotificationChannel target = channel;
        try {
            db.transaction(() -> enqueue(rule, target, msg));
        } catch (RuntimeException e) {
            // Without an outbox row nothing else would record this delivery.
            notificationHistoryService.recordInBackground(rule, msg, NotificationHistoryService.FAILED,
                    "failed to enqueue: " + message(e));
            Log.error("failed to enqueue notification (rule=" + rule.id() + ", channel=" + rule.channelName() + ")", e);
            return false;
        }
        if (!msg.recovered()) {
            cooldowns.recordFire(rule.id());
        }
        drain.wake();
        return true;
    }

    static String message(Throwable e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    /** Adds the rule's name, severity and project link to a message. */
    NotificationMessage prepare(NotificationRuleWithChannel rule, NotificationMessage msg) {
        NotificationMessage out = msg.withRule(rule.ruleType(), rule.name());
        // The rule's severity grades the alert, not the notice that closes it.
        if (!rule.severity().isEmpty() && !msg.recovered()) {
            out = out.withSeverity(rule.severity());
        }
        String link = messages.dashboardUrl(msg.url());
        String pinned = messages.dashboardUrl(withProjectId(msg.url(), rule.projectId()));
        // Slack and GitHub show only the body's link, so it is pinned too.
        String body = pinned.equals(link) ? msg.body()
                : msg.body().replace("View details: " + link, "View details: " + pinned);
        return out.withBody(body).withUrl(pinned);
    }

    /** Without it the link opens whichever project the reader selected last. */
    static String withProjectId(String path, UUID projectId) {
        if (!path.startsWith("/") || Uuids.isNil(projectId) || path.contains("projectId=")) {
            return path;
        }
        return path + (path.contains("?") ? "&" : "?") + "projectId=" + projectId;
    }

    int enqueue(NotificationRuleWithChannel rule, NotificationChannel channel, NotificationMessage msg) {
        int id = outbox.enqueue(new Outbox.Delivery(OutboxDelivery.KIND_RULE, channel.channelType(), channel.config(), msg,
                null, "", null, rule.id(), rule.projectId(), channel.name()));
        if (!msg.recovered()) {
            alertListeners.fired(new AlertListener.Alert(rule.projectId(), rule.id(), "delivery-" + id, rule.ruleType(),
                    msg.issueHash(), msg.subject(), msg.body()));
        }
        return id;
    }
}
