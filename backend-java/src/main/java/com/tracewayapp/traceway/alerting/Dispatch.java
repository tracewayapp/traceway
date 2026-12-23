package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.FiredNotification;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationChannel;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationRuleWithChannel;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.oncall.Pager;
import com.tracewayapp.traceway.outbox.Drain;
import com.tracewayapp.traceway.outbox.Outbox;
import com.tracewayapp.traceway.outbox.OutboxDelivery;
import com.tracewayapp.traceway.util.Uuids;
import java.io.IOException;
import java.time.Instant;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** Turns a rule's message into a durable commitment: an on-call page, or an outbox row for the drain worker. */
final class Dispatch {
    private Dispatch() {}

    static final String ESCALATION = "escalation";

    /**
     * Commits the notification without any network I/O; true once it is persisted. The cooldown starts here, so a rule
     * cannot fire again while the outbox is still retrying.
     */
    static boolean dispatch(NotificationRuleWithChannel rule, NotificationMessage raw) {
        NotificationMessage msg = prepare(rule, raw);
        NotificationChannel channel;
        try {
            channel = Db.transaction(tx -> NotificationChannelRepository.get().findById(tx, rule.channelId())).orElse(null);
        } catch (RuntimeException e) {
            channel = null;
        }
        if (channel == null) {
            recordAsync(rule, msg, "failed", "failed to load channel");
            return false;
        }
        if (channel.channelType().equals(ESCALATION)) {
            boolean opened;
            try {
                opened = Pager.openPage(channel.config(), rule, msg);
            } catch (Exception e) {
                recordAsync(rule, msg, "failed", message(e));
                Log.error("failed to open page (rule=" + rule.id() + ")", e);
                return false;
            }
            Cooldowns.recordFire(rule.id());
            recordAsync(rule, msg, opened ? "sent" : "deduped", "");
            return true;
        }
        NotificationChannel target = channel;
        try {
            Db.transaction(tx -> enqueue(tx, rule, target, msg));
        } catch (RuntimeException e) {
            // Without an outbox row nothing else would record this delivery.
            recordAsync(rule, msg, "failed", "failed to enqueue: " + message(e));
            Log.error("failed to enqueue notification (rule=" + rule.id() + ", channel=" + rule.channelName() + ")", e);
            return false;
        }
        if (!msg.recovered()) {
            Cooldowns.recordFire(rule.id());
        }
        Drain.wake();
        return true;
    }

    static String message(Throwable e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    /** Adds the rule's name, severity and project link to a message. */
    static NotificationMessage prepare(NotificationRuleWithChannel rule, NotificationMessage msg) {
        NotificationMessage out = msg.withRule(rule.ruleType(), rule.name());
        // The rule's severity grades the alert, not the notice that closes it.
        if (!rule.severity().isEmpty() && !msg.recovered()) {
            out = out.withSeverity(rule.severity());
        }
        String link = Messages.dashboardUrl(msg.url());
        String pinned = Messages.dashboardUrl(withProjectId(msg.url(), rule.projectId()));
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

    static int enqueue(Handle tx, NotificationRuleWithChannel rule, NotificationChannel channel, NotificationMessage msg) {
        int id = Outbox.enqueue(tx, new Outbox.Delivery(OutboxDelivery.KIND_RULE, channel.channelType(), channel.config(), msg,
                null, "", null, rule.id(), rule.projectId(), channel.name()));
        if (!msg.recovered()) {
            AlertHooks.fired(tx, new AlertHooks.Alert(rule.projectId(), rule.id(), "delivery-" + id, rule.ruleType(),
                    msg.issueHash(), msg.subject(), msg.body()));
        }
        return id;
    }

    static void recordAsync(NotificationRuleWithChannel rule, NotificationMessage msg, String status, String error) {
        Thread.ofVirtual().name("fired-notification").start(() -> record(rule, msg, status, error));
    }

    /** Writes one row of the notification history; a failure is only reported. */
    static void record(NotificationRuleWithChannel rule, NotificationMessage msg, String status, String error) {
        write(rule.projectId(), rule.id(), rule.ruleType(), rule.name(), rule.channelType(), rule.channelName(), msg, status, error);
    }

    private static void write(UUID projectId, int ruleId, String ruleType, String ruleName, String channelType,
                              String channelName, NotificationMessage msg, String status, String error) {
        try {
            FiredNotificationRepository.get().insert(new FiredNotification(projectId, ruleId, ruleType, ruleName, channelType,
                    channelName, msg.severity(), clean(msg.subject()), clean(msg.body()), status, clean(error), msg.endpoint(),
                    msg.url(), Instant.now()));
        } catch (RuntimeException e) {
            Log.error("failed to record fired notification", e);
        }
    }

    private static String clean(String s) {
        return s.replace("\0", "");
    }

    /** {@code notifications.AdapterSend}, the outbox's sender. */
    static void send(String adapterType, RawJson config, NotificationMessage msg) throws Exception {
        Adapter.create(adapterType, config).send(msg);
    }

    /**
     * {@code notifications.OnOutboxTerminal}: the history row of a rule delivery is written once its outcome is final. Page
     * deliveries are logged in {@code page_notifications} instead.
     */
    static void onDelivered(OutboxDelivery row, String status, String error) {
        if (!row.kind().equals(OutboxDelivery.KIND_RULE) || row.ruleId() == null || row.projectId() == null) {
            return;
        }
        NotificationMessage msg;
        try {
            msg = RawJson.decode(row.message(), NotificationMessage.class);
        } catch (IOException e) {
            Log.error("failed to decode outbox message for audit (row=" + row.id() + ")", e);
            return;
        }
        Thread.ofVirtual().name("fired-notification").start(() -> write(row.projectId(), row.ruleId(), msg.ruleType(),
                msg.ruleName(), row.adapterType(), row.channelName(), msg, status, error));
    }
}
