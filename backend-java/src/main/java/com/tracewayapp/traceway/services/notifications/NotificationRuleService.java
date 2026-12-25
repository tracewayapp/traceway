package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.dto.notifications.NotificationRuleRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.notifications.NotificationRule;
import com.tracewayapp.traceway.models.notifications.NotificationRuleFiring;
import com.tracewayapp.traceway.models.notifications.NotificationRuleWithChannel;
import com.tracewayapp.traceway.repositories.transactional.NotificationRuleFiringRepository;
import com.tracewayapp.traceway.repositories.transactional.NotificationRuleRepository;
import com.tracewayapp.traceway.repositories.transactional.NotificationRuleStateRepository;
import com.tracewayapp.traceway.services.oncall.Pager;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** What members do with the alert rules of a project; {@link Evaluator} and {@link EventAlerts} act on them. */
@Service
public class NotificationRuleService {
    private final NotificationRuleRepository notificationRuleRepository;
    private final NotificationRuleStateRepository notificationRuleStateRepository;
    private final NotificationRuleFiringRepository notificationRuleFiringRepository;
    private final NotificationChannelService notificationChannelService;
    private final RuleConfigs ruleConfigs;
    private final Cooldowns cooldowns;
    private final Pager pager;

    NotificationRuleService(NotificationRuleRepository notificationRuleRepository,
            NotificationRuleStateRepository notificationRuleStateRepository,
            NotificationRuleFiringRepository notificationRuleFiringRepository,
            NotificationChannelService notificationChannelService, RuleConfigs ruleConfigs, Cooldowns cooldowns, Pager pager) {
        this.notificationRuleRepository = notificationRuleRepository;
        this.notificationRuleStateRepository = notificationRuleStateRepository;
        this.notificationRuleFiringRepository = notificationRuleFiringRepository;
        this.notificationChannelService = notificationChannelService;
        this.ruleConfigs = ruleConfigs;
        this.cooldowns = cooldowns;
        this.pager = pager;
    }

    public List<NotificationRuleWithChannel> list(UUID projectId) {
        return notificationRuleRepository.findByProjectWithChannel(projectId);
    }

    @Transactional
    public NotificationRule create(UUID projectId, int userId, NotificationRuleRequest request) {
        requireUsable(projectId, request);
        NotificationRule rule = NotificationRule.created(projectId, request.channelId(), request.name(), request.ruleType(),
                request.config(), request.cooldownMinutes(), request.severity(), userId);
        return rule.withId(notificationRuleRepository.create(rule));
    }

    /** What fired under the old condition says nothing about a new one, so its pages are resolved and the rule starts over. */
    @Transactional
    public NotificationRule update(UUID projectId, int id, NotificationRuleRequest request) {
        NotificationRule before = lock(projectId, id).orElseThrow(NotificationRuleService::notFound);
        requireUsable(projectId, request);
        NotificationRule edited = before.edited(request.channelId(), request.name(), request.ruleType(), request.config(),
                request.cooldownMinutes(), request.severity());
        if (edited.watchesTheSameAs(before)) {
            notificationRuleRepository.update(edited);
            return edited;
        }
        resolvePages(before);
        notificationRuleRepository.update(edited);
        cooldowns.clearRule(id);
        notificationRuleStateRepository.delete(id);
        return edited;
    }

    /** Does nothing when the project has no such rule. */
    @Transactional
    public void delete(UUID projectId, int id) {
        lock(projectId, id).ifPresent(rule -> {
            resolvePages(rule);
            notificationRuleRepository.delete(id);
            cooldowns.clearRule(id);
        });
    }

    /**
     * Turns a rule on or off.
     *
     * @param wanted read once the rule is found; null flips the rule
     */
    @Transactional
    public NotificationRule toggle(UUID projectId, int id, Supplier<@Nullable Boolean> wanted) {
        NotificationRule rule = lock(projectId, id).orElseThrow(NotificationRuleService::notFound);
        Boolean asked = wanted.get();
        boolean enabled = asked == null ? !rule.enabled() : asked;
        if (!enabled) {
            resolvePages(rule);
        }
        notificationRuleRepository.updateEnabled(id, enabled);
        return rule.withEnabled(enabled);
    }

    /** Keeps a rule quiet for a while, or ends that with 0 minutes or less. */
    @Transactional
    public NotificationRule snooze(UUID projectId, int id, int minutes) {
        NotificationRule rule = notificationRuleRepository.findById(id).filter(found -> found.projectId().equals(projectId))
                .orElseThrow(NotificationRuleService::notFound);
        Instant until = minutes > 0 ? Instant.now().plus(Duration.ofMinutes(minutes)) : null;
        notificationRuleRepository.updateSnoozedUntil(id, until);
        return rule.withSnoozedUntil(until);
    }

    private static ApiException notFound() {
        return ApiException.notFound("rule not found");
    }

    private Optional<NotificationRule> lock(UUID projectId, int id) {
        return notificationRuleRepository.findByIdForUpdate(id).filter(rule -> rule.projectId().equals(projectId));
    }

    private void requireUsable(UUID projectId, NotificationRuleRequest request) {
        if (notificationChannelService.find(projectId, request.channelId()).isEmpty()) {
            throw ApiException.invalid("Channel not found in this project.");
        }
        String problem = ruleConfigs.problem(projectId, request.ruleType(), request.config());
        if (problem != null) {
            throw ApiException.invalid(problem);
        }
    }

    /** Resolves the pages of a rule's open alerts and forgets the alerts, because nothing will close them any more. */
    private void resolvePages(NotificationRule rule) {
        long sloId = RuleConfigs.sloTarget(rule.ruleType(), rule.config());
        if (sloId != 0) {
            pager.resolveRulePage(rule.id(), SloAlertSource.dedupToken(sloId));
            notificationRuleStateRepository.delete(rule.id());
            return;
        }
        for (NotificationRuleFiring firing : notificationRuleFiringRepository.findByRule(rule.id())) {
            pager.resolveRulePage(rule.id(), firing.token());
        }
        notificationRuleFiringRepository.deleteByRule(rule.id());
    }
}
