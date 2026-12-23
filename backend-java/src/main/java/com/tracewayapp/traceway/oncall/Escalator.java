package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.accounts.AuthTokens;
import com.tracewayapp.traceway.accounts.Models.User;
import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.accounts.UserRepository;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationChannel;
import com.tracewayapp.traceway.alerting.NotificationChannelRepository;
import com.tracewayapp.traceway.alerting.NotificationEmail;
import com.tracewayapp.traceway.alerting.NotificationMessage;
import com.tracewayapp.traceway.alerting.SmsAdapter;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.oncall.OncallModels.Page;
import com.tracewayapp.traceway.oncall.OncallModels.PageNotification;
import com.tracewayapp.traceway.oncall.OncallModels.PolicyDefinition;
import com.tracewayapp.traceway.oncall.OncallModels.PolicyStep;
import com.tracewayapp.traceway.oncall.OncallModels.StepTarget;
import com.tracewayapp.traceway.oncall.OncallModels.UserContactMethod;
import com.tracewayapp.traceway.oncall.OncallModels.UserNotificationRule;
import com.tracewayapp.traceway.outbox.Drain;
import com.tracewayapp.traceway.outbox.Outbox;
import com.tracewayapp.traceway.outbox.OutboxDelivery;
import com.tracewayapp.traceway.util.GoQuote;
import com.tracewayapp.traceway.util.GoStrings;
import com.tracewayapp.traceway.util.Worker;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jdbi.v3.core.Handle;

/**
 * Advances due pages level by level until someone acknowledges them. A tick only writes: the deliveries go to the outbox,
 * which owns sending and retries, and an acknowledge cancels the ones still queued.
 */
public final class Escalator {
    private Escalator() {}

    private static final int ADVISORY_LOCK = 824737002;
    /** {@code page_notifications.target_desc} on PostgreSQL. */
    private static final int MAX_DESC_BYTES = 300;

    /**
     * The page was acknowledged or resolved after the due check. Its cancel could not see the deliveries this claim
     * inserted, so they must roll back.
     */
    private static final class ClaimLost extends RuntimeException {
        ClaimLost() {
            super("page claim lost to a concurrent acknowledge/resolve", null, false, false);
        }
    }

    private static Config config;
    private static final Worker WORKER = new Worker("oncall.escalate",
            () -> Monitoring.runTask("oncall.escalate", () -> tick(Instant.now())));

    static void init(Config cfg) {
        config = cfg;
    }

    static void start() {
        WORKER.start(Config.pollSeconds(config.oncallPollSeconds, 30));
    }

    static void stop() {
        WORKER.stop();
    }

    /** A freshly opened page notifies its first level now instead of at the next poll. */
    public static void wake() {
        WORKER.wake();
    }

    static void tick(Instant now) {
        List<Integer> due;
        try {
            due = Db.transaction(tx -> PageRepository.get().findDue(tx, now)).stream().map(Page::id).toList();
        } catch (RuntimeException e) {
            Log.errorOnSpan("escalator tick failed", e);
            return;
        }
        if (due.isEmpty()) {
            Monitoring.skipTask();
            return;
        }
        int enqueued = 0;
        // One transaction per page, so a page that fails does not hold back the others.
        for (int pageId : due) {
            try {
                enqueued += Db.transaction(tx -> {
                    if (!Db.isSqlite()) {
                        tx.execute("SELECT pg_advisory_xact_lock(" + ADVISORY_LOCK + ")");
                    }
                    Page page = PageRepository.get().findDueById(tx, pageId, now).orElse(null);
                    return page == null ? 0 : escalate(tx, page, now);
                });
            } catch (ClaimLost e) {
                // A benign race.
            } catch (RuntimeException e) {
                Log.errorOnSpan("failed to escalate page " + pageId, e);
            }
        }
        if (enqueued > 0) {
            Drain.wake();
        }
    }

    /** Moves the page to its next level and queues the deliveries; returns how many. */
    private static int escalate(Handle tx, Page page, Instant now) {
        PolicyDefinition def;
        try {
            def = Definitions.policy(page.policySnapshot());
        } catch (InvalidException e) {
            def = null;
        }
        if (def == null || def.steps() == null || def.steps().isEmpty()) {
            Log.error("page " + page.id() + " has an unusable policy snapshot, stopping its escalation", null);
            advance(tx, page, page.escalationLevel(), page.repeatIteration(), null, now);
            return 0;
        }
        int level = page.escalationLevel() + 1;
        if (level >= def.steps().size()) {
            advance(tx, page, page.escalationLevel(), page.repeatIteration(), null, now);
            return 0;
        }
        PolicyStep step = def.steps().get(level);
        int enqueued = 0;
        Set<Integer> notified = new HashSet<>();
        for (StepTarget target : step.targets() == null ? List.<StepTarget>of() : step.targets()) {
            switch (target.type()) {
                case "schedule", "team", "user" -> {
                    for (int userId : users(tx, page.organizationId(), target, now)) {
                        if (notified.add(userId)) {
                            enqueued += notifyUser(tx, page, level, userId, now);
                        }
                    }
                }
                case "channel" -> enqueued += notifyChannel(tx, page, level, target.id(), now);
                default -> Log.error("page " + page.id() + " step " + level + " has unknown target type "
                        + GoQuote.quote(target.type()), null);
            }
        }
        Instant next = now.plus(Duration.ofMinutes(step.delayMinutes()));
        if (level < def.steps().size() - 1) {
            advance(tx, page, level, page.repeatIteration(), next, now);
        } else if (page.repeatIteration() < def.repeatCount()) {
            advance(tx, page, -1, page.repeatIteration() + 1, next, now);
        } else {
            // Exhausted: it stays open until someone acts on it, but nothing further is sent.
            advance(tx, page, level, page.repeatIteration(), null, now);
        }
        return enqueued;
    }

    private static void advance(Handle tx, Page page, int level, int iteration, Instant next, Instant now) {
        if (!PageRepository.get().updateEscalationState(tx, page.id(), level, iteration, next, now)) {
            throw new ClaimLost();
        }
    }

    /** The people a target means now. A target that is gone is reported and means nobody. */
    private static List<Integer> users(Handle tx, int organizationId, StepTarget target, Instant now) {
        switch (target.type()) {
            case "schedule" -> {
                List<Integer> users = OncallService.onCallForSchedule(tx, target.id(), now).stream().toList();
                if (users.isEmpty()) {
                    Log.error("escalation target schedule " + target.id() + " resolved to nobody on call", null);
                }
                return users;
            }
            case "team" -> {
                if (TeamRepository.get().findById(tx, target.id()).filter(t -> t.organizationId() == organizationId).isEmpty()) {
                    Log.error("escalation target team " + target.id() + " no longer exists", null);
                    return List.of();
                }
                return TeamRepository.get().memberUserIds(tx, target.id());
            }
            default -> {
                if (OrganizationRepository.get().getUserRole(tx, organizationId, target.id()).isEmpty()) {
                    Log.error("escalation target user " + target.id() + " is no longer an organization member", null);
                    return List.of();
                }
                return List.of(target.id());
            }
        }
    }

    /** An adapter with its config, and how the delivery log names it. */
    record Destination(String type, RawJson config, String desc) {}

    private record ChainStep(Destination to, Duration delay) {}

    /**
     * Queues the user's notification rules for the page's urgency, all at once and staggered by their delays. Without a
     * usable rule every enabled method is notified now, and without any method the account email.
     */
    private static int notifyUser(Handle tx, Page page, int level, int userId, Instant now) {
        User user = UserRepository.get().findById(tx, userId).orElse(null);
        if (user == null) {
            return 0;
        }
        // Dropped here and not at delivery, so a user whose only method is an SMS left over from Twilio is still paged.
        List<UserContactMethod> methods = ContactMethodRepository.get().findEnabledByUser(tx, userId).stream()
                .filter(m -> !m.methodType().equals("sms") || config.twilioEnabled()).toList();
        Map<Integer, UserContactMethod> byId = methods.stream()
                .collect(Collectors.toMap(UserContactMethod::id, Function.identity()));
        String urgency = page.urgency().isEmpty() ? Definitions.urgency("", page.severity()) : page.urgency();
        List<UserNotificationRule> rules = ContactMethodRepository.get().findRules(tx, userId, urgency);
        List<ChainStep> chain = new ArrayList<>();
        boolean droppedFirst = false;
        for (UserNotificationRule rule : rules) {
            UserContactMethod method = byId.get(rule.contactMethodId());
            Destination to = method == null ? null : destination(user, method);
            if (to != null) {
                chain.add(new ChainStep(to, Duration.ofMinutes(rule.delayMinutes())));
            } else if (chain.isEmpty()) {
                droppedFirst = true;
            }
        }
        if (!chain.isEmpty()) {
            // The first step left still pages at once when the one that did was dropped.
            Duration offset = droppedFirst ? chain.getFirst().delay : Duration.ZERO;
            for (ChainStep step : chain) {
                send(tx, page, level, userId, step.to, step.delay.minus(offset), now);
            }
            return chain.size();
        }
        if (!rules.isEmpty()) {
            Log.error("user " + userId + " has " + urgency + "-urgency notification rules but no usable steps, falling back", null);
        }
        List<Destination> all = methods.isEmpty() ? List.of(email(user.email(), ""))
                : methods.stream().map(m -> destination(user, m)).filter(d -> d != null).toList();
        all.forEach(to -> send(tx, page, level, userId, to, Duration.ZERO, now));
        return all.size();
    }

    private static Destination destination(User user, UserContactMethod method) {
        return switch (method.methodType()) {
            case "email" -> email(user.email(), emailOverride(method.config()));
            case "sms" -> {
                String number = phoneNumber(method.config());
                yield new Destination("sms", method.config(), number.isEmpty() ? "sms" : SmsAdapter.mask(number) + " (sms)");
            }
            case "slack", "pushover", "telegram" -> new Destination(method.methodType(), method.config(),
                    user.name() + " (" + method.methodType() + ")");
            default -> {
                Log.error("user " + user.id() + " has a contact method of unsupported type " + GoQuote.quote(method.methodType()), null);
                yield null;
            }
        };
    }

    private static void send(Handle tx, Page page, int level, int userId, Destination to, Duration delay, Instant now) {
        String token = AuthTokens.opaque("twk_");
        Instant at = now.plus(delay);
        boolean later = delay.isPositive();
        String desc = later ? to.desc + ", +" + delay.toMinutes() + "m" : to.desc;
        int id = PageNotificationRepository.get().create(tx, new PageNotification(0, page.id(), level, page.repeatIteration(),
                userId, truncate(desc), to.type, OutboxDelivery.PENDING, "", at, AuthTokens.hash(token), now, null));
        Outbox.enqueue(tx, new Outbox.Delivery(OutboxDelivery.KIND_PAGE, to.type, to.config,
                message(page, level, config.publicBaseUrlOrDev() + "/ack/" + token), later ? at : null,
                Outbox.pageCancelKey(page.id()), id, null, null, ""));
    }

    /** The log keeps {@code channel} as the method. The message links to the dashboard: a token in a shared room names nobody. */
    private static int notifyChannel(Handle tx, Page page, int level, int channelId, Instant now) {
        NotificationChannel channel = NotificationChannelRepository.get().findById(tx, channelId).orElse(null);
        if (channel == null || channel.channelType().equals("escalation")) {
            Log.error("escalation target channel " + channelId + " no longer exists or is not deliverable", null);
            return 0;
        }
        int id = PageNotificationRepository.get().create(tx, new PageNotification(0, page.id(), level, page.repeatIteration(),
                null, "Channel: " + channel.name(), "channel", OutboxDelivery.PENDING, "", now, "", now, null));
        Outbox.enqueue(tx, new Outbox.Delivery(OutboxDelivery.KIND_PAGE, channel.channelType(), channel.config(),
                message(page, level, dashboardLink(page)), null, Outbox.pageCancelKey(page.id()), id, null, null, ""));
        return 1;
    }

    /** Where the dashboard shows the page; the project id lets it switch to the page's project. */
    static String dashboardLink(Page page) {
        return config.publicBaseUrlOrDev() + "/on-call?page=" + page.id() + "&projectId=" + page.projectId();
    }

    private static NotificationMessage message(Page page, int level, String ackUrl) {
        int shown = level > 0 ? level + 1 : 0;
        String subject = (shown > 0 ? "[Page - escalation L" + shown + "] " : "[Page] ") + page.subject();
        String body = (page.body().isEmpty() ? "" : page.body() + "\n\n") + "Acknowledge this page: " + ackUrl;
        return NotificationMessage.of(subject, body, page.severity().isEmpty() ? NotificationMessage.CRITICAL : page.severity(),
                ackUrl, NotificationEmail.of(new NotificationEmail.EmailPage(page.body(), page.ruleName(), page.eventCount(), shown)))
                .withRule(page.ruleType(), page.ruleName());
    }

    /** An oversized label would fail the insert and roll back the claim. */
    static String truncate(String desc) {
        if (GoStrings.utf8Length(desc) <= MAX_DESC_BYTES) {
            return desc;
        }
        int bytes = 0;
        int end = 0;
        while (end < desc.length()) {
            int c = desc.codePointAt(end);
            bytes += c < 0x80 ? 1 : c < 0x800 ? 2 : c < 0x10000 ? 3 : 4;
            if (bytes > MAX_DESC_BYTES) {
                break;
            }
            end += Character.charCount(c);
        }
        return desc.substring(0, end);
    }

    static String phoneNumber(RawJson methodConfig) {
        record Sms(String phoneNumber) {}
        try {
            return OncallModels.nz(RawJson.decode(methodConfig, Sms.class).phoneNumber);
        } catch (IOException e) {
            return "";
        }
    }

    /** The address an email method replaces the account's with, or {@code ""}. */
    static String emailOverride(RawJson methodConfig) {
        record Override(String email) {}
        try {
            return OncallModels.nz(RawJson.decode(methodConfig, Override.class).email);
        } catch (IOException e) {
            return "";
        }
    }

    /** An override is masked in the delivery log, which every reader of the project sees. */
    static Destination email(String accountEmail, String override) {
        String to = override.isEmpty() ? accountEmail : override;
        return new Destination("email", RawJson.of(GoJson.h("recipients", List.of(to))),
                (override.isEmpty() ? accountEmail : mask(override)) + " (email)");
    }

    static String mask(String email) {
        int at = email.lastIndexOf('@');
        return at <= 0 ? email : email.charAt(0) + "***" + email.substring(at);
    }
}
