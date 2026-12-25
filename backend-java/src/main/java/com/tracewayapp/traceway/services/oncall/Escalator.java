package com.tracewayapp.traceway.services.oncall;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.lifecycle.BackgroundWork;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.models.notifications.NotificationChannel;
import com.tracewayapp.traceway.models.notifications.NotificationEmail;
import com.tracewayapp.traceway.models.notifications.NotificationEmail.EmailPage;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.models.notifications.OutboxDelivery;
import com.tracewayapp.traceway.models.oncall.Page;
import com.tracewayapp.traceway.models.oncall.PageNotification;
import com.tracewayapp.traceway.models.oncall.PolicyDefinition;
import com.tracewayapp.traceway.models.oncall.PolicyStep;
import com.tracewayapp.traceway.models.oncall.StepTarget;
import com.tracewayapp.traceway.models.oncall.UserContactMethod;
import com.tracewayapp.traceway.models.oncall.UserNotificationRule;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.transactional.ContactMethodRepository;
import com.tracewayapp.traceway.repositories.transactional.NotificationChannelRepository;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.PageNotificationRepository;
import com.tracewayapp.traceway.repositories.transactional.PageRepository;
import com.tracewayapp.traceway.repositories.transactional.TeamRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import com.tracewayapp.traceway.services.outbox.Drain;
import com.tracewayapp.traceway.services.outbox.Outbox;
import com.tracewayapp.traceway.util.AuthTokens;
import com.tracewayapp.traceway.util.Quoting;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.Worker;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * Advances due pages level by level until someone acknowledges them. A tick only writes: the deliveries go to the outbox,
 * which owns sending and retries, and an acknowledge cancels the ones still queued.
 */
@Service
public class Escalator extends BackgroundWork {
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

    @Override
    protected void begin() {
        worker.start(config.workers().escalationPoll());
    }

    @Override
    protected void end() {
        worker.stop();
    }

    /** A freshly opened page notifies its first level now instead of at the next poll. */
    public void wake() {
        worker.wake();
    }

    void tick(Instant now) {
        List<Integer> due;
        try {
            due = db.transaction(() -> pageRepository.findDue(now)).stream().map(Page::id).toList();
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
                enqueued += db.transaction(() -> {
                    db.lockForTransaction(ADVISORY_LOCK);
                    Page page = pageRepository.findDueById(pageId, now).orElse(null);
                    return page == null ? 0 : escalate(page, now);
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
    private int escalate(Page page, Instant now) {
        PolicyDefinition def;
        try {
            def = Definitions.policy(page.policySnapshot());
        } catch (InvalidException e) {
            def = null;
        }
        if (def == null || def.steps() == null || def.steps().isEmpty()) {
            Log.error("page " + page.id() + " has an unusable policy snapshot, stopping its escalation", null);
            advance(page, page.escalationLevel(), page.repeatIteration(), null, now);
            return 0;
        }
        int level = page.escalationLevel() + 1;
        if (level >= def.steps().size()) {
            advance(page, page.escalationLevel(), page.repeatIteration(), null, now);
            return 0;
        }
        PolicyStep step = def.steps().get(level);
        int enqueued = 0;
        Set<Integer> notified = new HashSet<>();
        for (StepTarget target : step.targets() == null ? List.<StepTarget>of() : step.targets()) {
            switch (target.type()) {
                case StepTarget.SCHEDULE, StepTarget.TEAM, StepTarget.USER -> {
                    for (int userId : users(page.organizationId(), target, now)) {
                        if (notified.add(userId)) {
                            enqueued += notifyUser(page, level, userId, now);
                        }
                    }
                }
                case StepTarget.CHANNEL -> enqueued += notifyChannel(page, level, target.id(), now);
                default -> Log.error("page " + page.id() + " step " + level + " has unknown target type "
                        + Quoting.quote(target.type()), null);
            }
        }
        Instant next = now.plus(Duration.ofMinutes(step.delayMinutes()));
        if (level < def.steps().size() - 1) {
            advance(page, level, page.repeatIteration(), next, now);
        } else if (page.repeatIteration() < def.repeatCount()) {
            advance(page, -1, page.repeatIteration() + 1, next, now);
        } else {
            // Exhausted: it stays open until someone acts on it, but nothing further is sent.
            advance(page, level, page.repeatIteration(), null, now);
        }
        return enqueued;
    }

    private void advance(Page page, int level, int iteration, Instant next, Instant now) {
        if (!pageRepository.updateEscalationState(page.id(), level, iteration, next, now)) {
            throw new ClaimLost();
        }
    }

    /** The people a target means now. A target that is gone is reported and means nobody. */
    private List<Integer> users(int organizationId, StepTarget target, Instant now) {
        switch (target.type()) {
            case StepTarget.SCHEDULE -> {
                List<Integer> users = oncallService.onCallForSchedule(target.id(), now).stream().toList();
                if (users.isEmpty()) {
                    Log.error("escalation target schedule " + target.id() + " resolved to nobody on call", null);
                }
                return users;
            }
            case StepTarget.TEAM -> {
                if (teamRepository.findById(target.id()).filter(t -> t.organizationId() == organizationId).isEmpty()) {
                    Log.error("escalation target team " + target.id() + " no longer exists", null);
                    return List.of();
                }
                return teamRepository.memberUserIds(target.id());
            }
            default -> {
                if (organizationRepository.getUserRole(organizationId, target.id()).isEmpty()) {
                    Log.error("escalation target user " + target.id() + " is no longer an organization member", null);
                    return List.of();
                }
                return List.of(target.id());
            }
        }
    }

    private record ChainStep(Destination to, Duration delay) {}

    /**
     * Queues the user's notification rules for the page's urgency, all at once and staggered by their delays. Without a
     * usable rule every enabled method is notified now, and without any method the account email.
     */
    private int notifyUser(Page page, int level, int userId, Instant now) {
        User user = userRepository.findById(userId).orElse(null);
        if (user == null) {
            return 0;
        }
        // Dropped here and not at delivery, so a user whose only method is an SMS left over from Twilio is still paged.
        List<UserContactMethod> methods = contactMethodRepository.findEnabledByUser(userId).stream()
                .filter(method -> !method.isSms() || config.twilio().isSet()).toList();
        Map<Integer, UserContactMethod> byId = methods.stream()
                .collect(Collectors.toMap(UserContactMethod::id, Function.identity()));
        String urgency = page.urgency().isEmpty() ? Definitions.urgency("", page.severity()) : page.urgency();
        List<UserNotificationRule> rules = contactMethodRepository.findRules(userId, urgency);
        List<ChainStep> chain = new ArrayList<>();
        boolean droppedFirst = false;
        for (UserNotificationRule rule : rules) {
            UserContactMethod method = byId.get(rule.contactMethodId());
            Destination to = method == null ? null : Destination.of(user, method).orElse(null);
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
                send(page, level, userId, step.to, step.delay.minus(offset), now);
            }
            return chain.size();
        }
        if (!rules.isEmpty()) {
            Log.error("user " + userId + " has " + urgency + "-urgency notification rules but no usable steps, falling back",
                    null);
        }
        List<Destination> all = methods.isEmpty() ? List.of(Destination.account(user))
                : methods.stream().flatMap(method -> Destination.of(user, method).stream()).toList();
        all.forEach(to -> send(page, level, userId, to, Duration.ZERO, now));
        return all.size();
    }

    private void send(Page page, int level, int userId, Destination to, Duration delay, Instant now) {
        String token = AuthTokens.opaque(AckService.TOKEN_PREFIX);
        Instant at = now.plus(delay);
        boolean later = delay.isPositive();
        String desc = later ? to.description() + ", +" + delay.toMinutes() + "m" : to.description();
        int id = pageNotificationRepository.create(new PageNotification(0, page.id(), level, page.repeatIteration(),
                userId, truncate(desc), to.type(), OutboxDelivery.PENDING, "", at, AuthTokens.hash(token), now, null));
        outbox.enqueue(new Outbox.Delivery(OutboxDelivery.KIND_PAGE, to.type(), to.config(),
                message(page, level, config.server().linkUrl() + "/ack/" + token), later ? at : null,
                Outbox.pageCancelKey(page.id()), id, null, null, ""));
    }

    /** The log keeps {@code channel} as the method. The message links to the dashboard: a token in a shared room names nobody. */
    private int notifyChannel(Page page, int level, int channelId, Instant now) {
        NotificationChannel channel = notificationChannelRepository.findById(channelId).orElse(null);
        if (channel == null || channel.opensPages()) {
            Log.error("escalation target channel " + channelId + " no longer exists or is not deliverable", null);
            return 0;
        }
        int id = pageNotificationRepository.create(new PageNotification(0, page.id(), level, page.repeatIteration(),
                null, "Channel: " + channel.name(), "channel", OutboxDelivery.PENDING, "", now, "", now, null));
        outbox.enqueue(new Outbox.Delivery(OutboxDelivery.KIND_PAGE, channel.channelType(), channel.config(),
                message(page, level, dashboardLink(page)), null, Outbox.pageCancelKey(page.id()), id, null, null, ""));
        return 1;
    }

    /** Where the dashboard shows the page; the project id lets it switch to the page's project. */
    String dashboardLink(Page page) {
        return config.server().linkUrl() + "/on-call?page=" + page.id() + "&projectId=" + page.projectId();
    }

    private static NotificationMessage message(Page page, int level, String ackUrl) {
        int shown = level > 0 ? level + 1 : 0;
        String subject = (shown > 0 ? "[Page - escalation L" + shown + "] " : "[Page] ") + page.subject();
        String body = (page.body().isEmpty() ? "" : page.body() + "\n\n") + "Acknowledge this page: " + ackUrl;
        String severity = page.severity().isEmpty() ? NotificationMessage.CRITICAL : page.severity();
        EmailPage email = new EmailPage(page.body(), page.ruleName(), page.eventCount(), shown);
        return NotificationMessage.of(subject, body, severity, ackUrl, NotificationEmail.of(email))
                .withRule(page.ruleType(), page.ruleName());
    }

    /** An oversized label would fail the insert and roll back the claim. */
    static String truncate(String desc) {
        if (Strings.utf8Length(desc) <= MAX_DESC_BYTES) {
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
}
