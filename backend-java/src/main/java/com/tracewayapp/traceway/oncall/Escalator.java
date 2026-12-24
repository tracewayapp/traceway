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
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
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
@Singleton
public final class Escalator {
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

    private final Config config;
    private final Db db;
    private final PageRepository pageRepository;
    private final TeamRepository teamRepository;
    private final OrganizationRepository organizationRepository;
    private final UserRepository userRepository;
    private final ContactMethodRepository contactMethodRepository;
    private final PageNotificationRepository pageNotificationRepository;
    private final NotificationChannelRepository notificationChannelRepository;
    private final Drain drain;
    private final OncallService oncallService;
    private final Outbox outbox;
    private final Worker worker = new Worker("oncall.escalate",
            () -> Monitoring.runTask("oncall.escalate", () -> tick(Instant.now())));


    @Inject
    Escalator(Config config, Db db, PageRepository pageRepository, TeamRepository teamRepository,
            OrganizationRepository organizationRepository, UserRepository userRepository,
            ContactMethodRepository contactMethodRepository, PageNotificationRepository pageNotificationRepository,
            NotificationChannelRepository notificationChannelRepository, Drain drain, OncallService oncallService,
            Outbox outbox) {
        this.config = config;
        this.db = db;
        this.pageRepository = pageRepository;
        this.teamRepository = teamRepository;
        this.organizationRepository = organizationRepository;
        this.userRepository = userRepository;
        this.contactMethodRepository = contactMethodRepository;
        this.pageNotificationRepository = pageNotificationRepository;
        this.notificationChannelRepository = notificationChannelRepository;
        this.drain = drain;
        this.oncallService = oncallService;
        this.outbox = outbox;
    }

    void start() {
        worker.start(Config.pollSeconds(config.oncallPollSeconds, 30));
    }

    void stop() {
        worker.stop();
    }

    /** A freshly opened page notifies its first level now instead of at the next poll. */
    public void wake() {
        worker.wake();
    }

    void tick(Instant now) {
        List<Integer> due;
        try {
            due = db.transaction(tx -> pageRepository.findDue(tx, now)).stream().map(Page::id).toList();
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
                enqueued += db.transaction(tx -> {
                    if (!db.isSqlite()) {
                        tx.execute("SELECT pg_advisory_xact_lock(" + ADVISORY_LOCK + ")");
                    }
                    Page page = pageRepository.findDueById(tx, pageId, now).orElse(null);
                    return page == null ? 0 : escalate(tx, page, now);
                });
            } catch (ClaimLost e) {
                // A benign race.
            } catch (RuntimeException e) {
                Log.errorOnSpan("failed to escalate page " + pageId, e);
            }
        }
        if (enqueued > 0) {
            drain.wake();
        }
    }

    /** Moves the page to its next level and queues the deliveries; returns how many. */
    private int escalate(Handle tx, Page page, Instant now) {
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

    private void advance(Handle tx, Page page, int level, int iteration, Instant next, Instant now) {
        if (!pageRepository.updateEscalationState(tx, page.id(), level, iteration, next, now)) {
            throw new ClaimLost();
        }
    }

    /** The people a target means now. A target that is gone is reported and means nobody. */
    private List<Integer> users(Handle tx, int organizationId, StepTarget target, Instant now) {
        switch (target.type()) {
            case "schedule" -> {
                List<Integer> users = oncallService.onCallForSchedule(tx, target.id(), now).stream().toList();
                if (users.isEmpty()) {
                    Log.error("escalation target schedule " + target.id() + " resolved to nobody on call", null);
                }
                return users;
            }
            case "team" -> {
                if (teamRepository.findById(tx, target.id()).filter(t -> t.organizationId() == organizationId).isEmpty()) {
                    Log.error("escalation target team " + target.id() + " no longer exists", null);
                    return List.of();
                }
                return teamRepository.memberUserIds(tx, target.id());
            }
            default -> {
                if (organizationRepository.getUserRole(tx, organizationId, target.id()).isEmpty()) {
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
    private int notifyUser(Handle tx, Page page, int level, int userId, Instant now) {
        User user = userRepository.findById(tx, userId).orElse(null);
        if (user == null) {
            return 0;
        }
        // Dropped here and not at delivery, so a user whose only method is an SMS left over from Twilio is still paged.
        List<UserContactMethod> methods = contactMethodRepository.findEnabledByUser(tx, userId).stream()
                .filter(m -> !m.methodType().equals("sms") || config.twilioEnabled()).toList();
        Map<Integer, UserContactMethod> byId = methods.stream()
                .collect(Collectors.toMap(UserContactMethod::id, Function.identity()));
        String urgency = page.urgency().isEmpty() ? Definitions.urgency("", page.severity()) : page.urgency();
        List<UserNotificationRule> rules = contactMethodRepository.findRules(tx, userId, urgency);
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

    private void send(Handle tx, Page page, int level, int userId, Destination to, Duration delay, Instant now) {
        String token = AuthTokens.opaque("twk_");
        Instant at = now.plus(delay);
        boolean later = delay.isPositive();
        String desc = later ? to.desc + ", +" + delay.toMinutes() + "m" : to.desc;
        int id = pageNotificationRepository.create(tx, new PageNotification(0, page.id(), level, page.repeatIteration(),
                userId, truncate(desc), to.type, OutboxDelivery.PENDING, "", at, AuthTokens.hash(token), now, null));
        outbox.enqueue(tx, new Outbox.Delivery(OutboxDelivery.KIND_PAGE, to.type, to.config,
                message(page, level, config.publicBaseUrlOrDev() + "/ack/" + token), later ? at : null,
                Outbox.pageCancelKey(page.id()), id, null, null, ""));
    }

    /** The log keeps {@code channel} as the method. The message links to the dashboard: a token in a shared room names nobody. */
    private int notifyChannel(Handle tx, Page page, int level, int channelId, Instant now) {
        NotificationChannel channel = notificationChannelRepository.findById(tx, channelId).orElse(null);
        if (channel == null || channel.channelType().equals("escalation")) {
            Log.error("escalation target channel " + channelId + " no longer exists or is not deliverable", null);
            return 0;
        }
        int id = pageNotificationRepository.create(tx, new PageNotification(0, page.id(), level, page.repeatIteration(),
                null, "Channel: " + channel.name(), "channel", OutboxDelivery.PENDING, "", now, "", now, null));
        outbox.enqueue(tx, new Outbox.Delivery(OutboxDelivery.KIND_PAGE, channel.channelType(), channel.config(),
                message(page, level, dashboardLink(page)), null, Outbox.pageCancelKey(page.id()), id, null, null, ""));
        return 1;
    }

    /** Where the dashboard shows the page; the project id lets it switch to the page's project. */
    String dashboardLink(Page page) {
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
