package com.tracewayapp.traceway.services.oncall;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.models.notifications.NotificationRuleWithChannel;
import com.tracewayapp.traceway.models.oncall.EscalationPolicy;
import com.tracewayapp.traceway.models.oncall.Page;
import com.tracewayapp.traceway.repositories.transactional.EscalationPolicyRepository;
import com.tracewayapp.traceway.repositories.transactional.PageRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.services.notifications.AlertListener;
import com.tracewayapp.traceway.services.notifications.AlertListeners;
import com.tracewayapp.traceway.services.outbox.Outbox;
import com.tracewayapp.traceway.util.Quoting;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;


/** Opens, acknowledges and resolves on-call pages. The {@link Escalator} does all notifying. */
@Service
public class Pager {
    private final Db db;
    private final Escalator escalator;
    private final PageRepository pageRepository;
    private final EscalationPolicyRepository escalationPolicyRepository;
    private final ProjectRepository projectRepository;
    private final AlertListeners alertListeners;
    private final Outbox outbox;

    Pager(Db db, Escalator escalator, PageRepository pageRepository, EscalationPolicyRepository escalationPolicyRepository,
            ProjectRepository projectRepository, AlertListeners alertListeners, Outbox outbox) {
        this.db = db;
        this.escalator = escalator;
        this.pageRepository = pageRepository;
        this.escalationPolicyRepository = escalationPolicyRepository;
        this.projectRepository = projectRepository;
        this.alertListeners = alertListeners;
        this.outbox = outbox;
    }

    private record Opening(String issueHash, int policyId, UUID projectId, Integer ruleId, String ruleName, String ruleType,
                           String subject, String body, String url, String severity, String dedupKey) {}

    /** The policy of an escalation channel's config, 0 when it is missing or malformed. */
    public static int policyId(RawJson channelConfig) {
        record Config(int policyId) {}
        try {
            return RawJson.decode(channelConfig, Config.class).policyId;
        } catch (JacksonException e) {
            return 0;
        }
    }

    /** Opens the page of a rule on an escalation channel; false when it joined one that is still unresolved. */
    public boolean openPage(RawJson channelConfig, NotificationRuleWithChannel rule, NotificationMessage msg) throws Exception {
        return open(opening(channelConfig, rule, msg));
    }

    /** Opens a rule's page, or resolves it for a recovery, in the caller's transaction. Wake the escalator after it. */
    public boolean applyRulePage(RawJson channelConfig, NotificationRuleWithChannel rule, NotificationMessage msg)
            throws Exception {
        return msg.recovered() ? resolveRulePage(rule.id(), msg.dedupToken())
                : openOrCount(opening(channelConfig, rule, msg));
    }

    private static Opening opening(RawJson channelConfig, NotificationRuleWithChannel rule, NotificationMessage msg)
            throws Exception {
        int policyId = policyId(channelConfig);
        if (policyId == 0) {
            throw new Exception("escalation channel config has no policyId");
        }
        return new Opening(msg.issueHash(), policyId, rule.projectId(), rule.id(), rule.name(), rule.ruleType(), msg.subject(),
                msg.body(), msg.url(), msg.severity(), Page.dedupKey(rule.id(), msg.dedupToken()));
    }

    /** Opens a real page for the channel test button; false when the previous test page is still unresolved. */
    public boolean openTestPage(int policyId, UUID projectId, int channelId, String channelName) throws Exception {
        return open(new Opening("", policyId, projectId, null, "Channel test", "test",
                "Test page from channel " + Quoting.quote(channelName),
                "This is a test page sent from the escalation channel test button."
                        + " Acknowledge or resolve it from the On-Call page.",
                "", NotificationMessage.INFO, "test|channel:" + channelId));
    }

    private boolean open(Opening o) throws Exception {
        boolean opened;
        try {
            opened = db.transaction(() -> openOrCount(o));
        } catch (DuplicateKeyException e) {
            // A concurrent fire with the same key created the page, so this one is another event of it.
            db.transaction(() -> openOrCount(o));
            return false;
        }
        if (opened) {
            escalator.wake();
        }
        return opened;
    }

    /** False when a page with the key is open already: this is another event of it. */
    private boolean openOrCount(Opening o) throws Exception {
        Instant now = Instant.now();
        Optional<Page> existing = pageRepository.findUnresolvedByDedupKey(o.dedupKey);
        if (existing.isPresent()) {
            // Neither resets the escalation clock nor notifies again.
            pageRepository.bumpEvent(existing.get().id(), now);
            return false;
        }
        EscalationPolicy policy = escalationPolicyRepository.findById(o.policyId)
                .orElseThrow(() -> new Exception("escalation policy " + o.policyId + " not found"));
        if (projectRepository.findById(o.projectId)
                .filter(p -> Objects.equals(p.organizationId(), policy.organizationId())).isEmpty()) {
            throw new Exception("escalation policy " + o.policyId + " does not belong to the project's organization");
        }
        String policyUrgency = "";
        try {
            policyUrgency = Definitions.policy(policy.definition()).urgency();
        } catch (InvalidException e) {
            // The page still opens; the escalator reports the unusable snapshot.
        }
        // Resolved once: a later event of low severity must not flip a page in flight.
        String urgency = Definitions.urgency(policyUrgency, o.severity);
        int id = pageRepository.create(new Page(0, policy.organizationId(), o.projectId, policy.id(), policy.definition(), o.ruleId,
                o.ruleName, o.ruleType, o.subject, o.body, o.url, o.severity, urgency, Page.OPEN, o.dedupKey, 1, now, -1, 0,
                now, null, null, "", null, null, null, now, now));
        if (o.ruleId != null) {
            alertListeners.fired(new AlertListener.Alert(o.projectId, o.ruleId, "page-" + id, o.ruleType, o.issueHash, o.subject,
                    o.body));
        }
        return true;
    }

    /** Resolves the page a rule opened for a token; false when none was open. */
    public boolean resolveRulePage(int ruleId, String dedupToken) {
        return db.transaction(() -> pageRepository.findUnresolvedByDedupKey(Page.dedupKey(ruleId, dedupToken))
                .map(page -> resolve(page.id(), null, Instant.now())).orElse(false));
    }

    /** open to acknowledged, which cancels every queued delivery. False when the page was not open. */
    public boolean acknowledge(int pageId, Integer userId, String via, Instant now) {
        if (!pageRepository.acknowledge(pageId, userId, via, now)) {
            return false;
        }
        outbox.cancelByKey(Outbox.pageCancelKey(pageId));
        return true;
    }

    /** open or acknowledged to resolved; false when it was resolved already. */
    public boolean resolve(int pageId, Integer userId, Instant now) {
        if (!pageRepository.resolve(pageId, userId, now)) {
            return false;
        }
        outbox.cancelByKey(Outbox.pageCancelKey(pageId));
        return true;
    }

    /** Resolves, as the user, every unresolved page the issues opened; returns how many. */
    public int resolveIssuePages(UUID projectId, List<String> issueHashes, Integer userId) {
        Instant now = Instant.now();
        return (int) issueHashes.stream()
                .flatMap(hash -> pageRepository.findUnresolvedByIssueHash(projectId, hash).stream())
                .filter(page -> resolve(page.id(), userId, now)).count();
    }
}
