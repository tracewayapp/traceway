package com.tracewayapp.traceway.oncall;

import static com.tracewayapp.traceway.oncall.OncallModels.rulePageDedupKey;

import com.tracewayapp.traceway.alerting.AlertHooks;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationRuleWithChannel;
import com.tracewayapp.traceway.alerting.NotificationMessage;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.oncall.OncallModels.EscalationPolicy;
import com.tracewayapp.traceway.oncall.OncallModels.Page;
import com.tracewayapp.traceway.outbox.Outbox;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.util.GoQuote;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** Opens, acknowledges and resolves on-call pages. The {@link Escalator} does all notifying. */
@Singleton
public final class Pager {
    private final Db db;
    private final Escalator escalator;
    private final PageRepository pageRepository;
    private final EscalationPolicyRepository escalationPolicyRepository;
    private final ProjectRepository projectRepository;
    private final AlertHooks alertHooks;
    private final Outbox outbox;

    @Inject
    Pager(Db db, Escalator escalator, PageRepository pageRepository, EscalationPolicyRepository escalationPolicyRepository,
            ProjectRepository projectRepository, AlertHooks alertHooks, Outbox outbox) {
        this.db = db;
        this.escalator = escalator;
        this.pageRepository = pageRepository;
        this.escalationPolicyRepository = escalationPolicyRepository;
        this.projectRepository = projectRepository;
        this.alertHooks = alertHooks;
        this.outbox = outbox;
    }

    private record Opening(String issueHash, int policyId, UUID projectId, Integer ruleId, String ruleName, String ruleType,
                           String subject, String body, String url, String severity, String dedupKey) {}

    /** The policy of an escalation channel's config, 0 when it is missing or malformed. */
    public static int policyId(RawJson channelConfig) {
        record Config(int policyId) {}
        try {
            return RawJson.decode(channelConfig, Config.class).policyId;
        } catch (IOException e) {
            return 0;
        }
    }

    /** Opens the page of a rule on an escalation channel; false when it joined one that is still unresolved. */
    public boolean openPage(RawJson channelConfig, NotificationRuleWithChannel rule, NotificationMessage msg) throws Exception {
        return open(opening(channelConfig, rule, msg));
    }

    /** Opens a rule's page, or resolves it for a recovery, in the caller's transaction. Wake the escalator after it. */
    public boolean applyRulePage(Handle tx, RawJson channelConfig, NotificationRuleWithChannel rule,
                                        NotificationMessage msg) throws Exception {
        return msg.recovered() ? resolveRulePage(tx, rule.id(), msg.dedupToken())
                : open(tx, opening(channelConfig, rule, msg));
    }

    private static Opening opening(RawJson channelConfig, NotificationRuleWithChannel rule, NotificationMessage msg) throws Exception {
        int policyId = policyId(channelConfig);
        if (policyId == 0) {
            throw new Exception("escalation channel config has no policyId");
        }
        return new Opening(msg.issueHash(), policyId, rule.projectId(), rule.id(), rule.name(), rule.ruleType(), msg.subject(),
                msg.body(), msg.url(), msg.severity(), rulePageDedupKey(rule.id(), msg.dedupToken()));
    }

    /** Opens a real page for the channel test button; false when the previous test page is still unresolved. */
    public boolean openTestPage(int policyId, UUID projectId, int channelId, String channelName) throws Exception {
        return open(new Opening("", policyId, projectId, null, "Channel test", "test",
                "Test page from channel " + GoQuote.quote(channelName),
                "This is a test page sent from the escalation channel test button. Acknowledge or resolve it from the On-Call page.",
                "", NotificationMessage.INFO, "test|channel:" + channelId));
    }

    private boolean open(Opening o) throws Exception {
        boolean opened;
        try {
            opened = db.transaction(tx -> open(tx, o));
        } catch (Exception e) {
            if (!Database.isUniqueViolation(e)) {
                throw e;
            }
            // A concurrent fire with the same key created the page, so this one is another event of it.
            db.transaction(tx -> open(tx, o));
            return false;
        }
        if (opened) {
            escalator.wake();
        }
        return opened;
    }

    private boolean open(Handle tx, Opening o) throws Exception {
        Instant now = Instant.now();
        PageRepository pages = pageRepository;
        Optional<Page> existing = pages.findUnresolvedByDedupKey(tx, o.dedupKey);
        if (existing.isPresent()) {
            // Neither resets the escalation clock nor notifies again.
            pages.bumpEvent(tx, existing.get().id(), now);
            return false;
        }
        EscalationPolicy policy = escalationPolicyRepository.findById(tx, o.policyId)
                .orElseThrow(() -> new Exception("escalation policy " + o.policyId + " not found"));
        if (projectRepository.findById(tx, o.projectId)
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
        int id = pages.create(tx, new Page(0, policy.organizationId(), o.projectId, policy.id(), policy.definition(), o.ruleId,
                o.ruleName, o.ruleType, o.subject, o.body, o.url, o.severity, urgency, OncallModels.OPEN, o.dedupKey, 1, now, -1, 0,
                now, null, null, "", null, null, null, now, now));
        if (o.ruleId != null) {
            alertHooks.fired(tx, new AlertHooks.Alert(o.projectId, o.ruleId, "page-" + id, o.ruleType, o.issueHash, o.subject,
                    o.body));
        }
        return true;
    }

    /** Resolves the unresolved page a rule opened for a token, in a transaction of its own. */
    public void resolveRulePage(int ruleId, String dedupToken) {
        db.transaction(tx -> resolveRulePage(tx, ruleId, dedupToken));
    }

    /** A system resolve; false when no page was open. */
    public boolean resolveRulePage(Handle tx, int ruleId, String dedupToken) {
        return pageRepository.findUnresolvedByDedupKey(tx, rulePageDedupKey(ruleId, dedupToken))
                .map(page -> resolve(tx, page.id(), null, Instant.now())).orElse(false);
    }

    /** open to acknowledged, which cancels every queued delivery. False when the page was not open. */
    boolean acknowledge(Handle tx, int pageId, Integer userId, String via, Instant now) {
        if (!pageRepository.acknowledge(tx, pageId, userId, via, now)) {
            return false;
        }
        outbox.cancelByKey(tx, Outbox.pageCancelKey(pageId));
        return true;
    }

    /** open or acknowledged to resolved; false when it was resolved already. */
    boolean resolve(Handle tx, int pageId, Integer userId, Instant now) {
        if (!pageRepository.resolve(tx, pageId, userId, now)) {
            return false;
        }
        outbox.cancelByKey(tx, Outbox.pageCancelKey(pageId));
        return true;
    }

    /** Resolves, as the user, every unresolved page the issues opened; returns how many. */
    public int resolveIssuePages(Handle tx, UUID projectId, List<String> issueHashes, Integer userId) {
        Instant now = Instant.now();
        return (int) issueHashes.stream()
                .flatMap(hash -> pageRepository.findUnresolvedByIssueHash(tx, projectId, hash).stream())
                .filter(page -> resolve(tx, page.id(), userId, now)).count();
    }
}
