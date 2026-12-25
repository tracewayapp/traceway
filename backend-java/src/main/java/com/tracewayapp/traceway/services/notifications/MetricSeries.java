package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.MetricRuleConfig;
import com.tracewayapp.traceway.models.notifications.NotificationChannel;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.models.notifications.NotificationRule;
import com.tracewayapp.traceway.models.notifications.NotificationRuleFiring;
import com.tracewayapp.traceway.models.notifications.NotificationRuleWithChannel;
import com.tracewayapp.traceway.models.notifications.RuleType;
import com.tracewayapp.traceway.models.notifications.SeriesValue;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.transactional.NotificationChannelRepository;
import com.tracewayapp.traceway.repositories.transactional.NotificationRuleFiringRepository;
import com.tracewayapp.traceway.repositories.transactional.NotificationRuleRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;

/**
 * What a {@code metric_threshold} rule does with the series it read. A grouped rule keeps each
 * open alert in {@code notification_rule_firing}, keyed by series name, so it is closed after a restart too.
 */
@Service
public class MetricSeries {
    static final int MAX_NOTIFIED = 50;
    /** A firing series silent this long, while others still report, is gone (a replaced pod, a removed host). */
    private static final Duration SILENCE_LIMIT = Duration.ofHours(1);

    private final Cooldowns cooldowns;
    private final NotificationRuleRepository notificationRuleRepository;
    private final NotificationChannelRepository notificationChannelRepository;
    private final ProjectRepository projectRepository;
    private final NotificationRuleFiringRepository notificationRuleFiringRepository;
    private final ProjectNames projectNames;
    private final Db db;
    private final Dispatch dispatch;
    private final RuleDeliveries ruleDeliveries;
    private final NotificationHistoryService notificationHistoryService;

    MetricSeries(Cooldowns cooldowns, NotificationRuleRepository notificationRuleRepository,
            NotificationChannelRepository notificationChannelRepository, ProjectRepository projectRepository,
            NotificationRuleFiringRepository notificationRuleFiringRepository, ProjectNames projectNames, Db db,
            Dispatch dispatch, RuleDeliveries ruleDeliveries, NotificationHistoryService notificationHistoryService) {
        this.cooldowns = cooldowns;
        this.notificationRuleRepository = notificationRuleRepository;
        this.notificationChannelRepository = notificationChannelRepository;
        this.projectRepository = projectRepository;
        this.notificationRuleFiringRepository = notificationRuleFiringRepository;
        this.projectNames = projectNames;
        this.db = db;
        this.dispatch = dispatch;
        this.ruleDeliveries = ruleDeliveries;
        this.notificationHistoryService = notificationHistoryService;
    }

    /** The settings of a rule; the reason when they cannot be read. */
    static MetricRuleConfig config(RawJson raw) throws IOException {
        return RuleConfig.read(raw, MetricRuleConfig.class, RuleType.METRIC_THRESHOLD);
    }

    record Scan(List<SeriesValue> series, boolean truncated) {}

    /** True when the rule keeps its cooldown per series, so one breaching series cannot silence another. */
    static boolean isPerSeries(String ruleType, RawJson config) {
        // A release comparison fires once per release and segment, and keeps that itself.
        if (ruleType.equals(RuleType.METRIC_RELEASE_REGRESSION)) {
            return true;
        }
        record Groups(List<String> groupBy) {}
        if (!ruleType.equals(RuleType.METRIC_THRESHOLD)) {
            return false;
        }
        try {
            List<String> groupBy = RawJson.decode(config, Groups.class).groupBy;
            return groupBy != null && !groupBy.isEmpty();
        } catch (JacksonException e) {
            return false;
        }
    }

    static String label(List<String> groupBy, String key) {
        if (groupBy.isEmpty()) {
            return "";
        }
        String[] values = key.split(SeriesValue.KEY_SEPARATOR, -1);
        List<String> pairs = new ArrayList<>();
        for (int i = 0; i < groupBy.size(); i++) {
            String v = i < values.length ? values[i] : "";
            pairs.add(groupBy.get(i) + "=" + (v.isEmpty() ? "(empty)" : v));
        }
        return "{" + String.join(", ", pairs) + "}";
    }

    static String overflowToken(String metricName) {
        return metricName + ":overflow";
    }

    EvalResult evaluate(NotificationRule rule, MetricRuleConfig cfg, Scan scan, UUID projectId) throws Exception {
        if (cfg.groupBy().isEmpty()) {
            for (SeriesValue s : scan.series) {
                if (cfg.breaches(s)) {
                    return EvalResult.fired(Messages.metricThreshold(cfg.metricName(), s.value(), cfg.operator(),
                            cfg.thresholdValue(), cfg.aggregation(), cfg.lookbackMinutes(), projectNames.of(projectId)));
                }
            }
            return EvalResult.NOTHING;
        }
        // Nothing reporting is an outage of the metric, not a recovery of its series.
        if (!scan.series.isEmpty()) {
            grouped(rule, cfg, scan, projectId);
        }
        return EvalResult.NOTHING;
    }

    private void grouped(NotificationRule rule, MetricRuleConfig cfg, Scan scan, UUID projectId) throws Exception {
        List<SeriesValue> series = scan.series.stream()
                .map(s -> new SeriesValue(s.key(), s.value(), s.insufficient(),
                        cfg.metricName() + label(cfg.groupBy(), s.key()))).toList();
        Duration cooldown = Minutes.of(rule.cooldownMinutes());
        List<SeriesValue> fresh = series.stream()
                .filter(s -> cfg.breaches(s) && !cooldowns.isDuplicate(dedupKey(rule.id(), s.key()), cooldown))
                .sorted(Comparator.comparingDouble((SeriesValue s) -> -Math.abs(s.value() - cfg.thresholdValue()))
                        .thenComparing(SeriesValue::key))
                .toList();
        RuleDelivery[] delivery = new RuleDelivery[1];
        NotificationMessage[] sending = new NotificationMessage[1];
        // An edit, a failed enqueue or a restart must never separate a page or outbox row from the state that will close it.
        Transitions done;
        try {
            done = db.transaction(() -> {
                NotificationRule current = notificationRuleRepository.findByIdForUpdate(rule.id()).orElse(null);
                if (current == null || !current.enabled() || !current.updatedAt().equals(rule.updatedAt())
                        || (current.snoozedUntil() != null && current.snoozedUntil().isAfter(Instant.now()))) {
                    return null;
                }
                NotificationChannel channel = notificationChannelRepository.findById(current.channelId()).orElse(null);
                if (channel == null || !channel.enabled()) {
                    return null;
                }
                Transitions t = transition(rule.id(), cfg, series, fresh, cooldown, scan.truncated, Instant.now());
                if (t.isEmpty()) {
                    return null;
                }
                Project project = projectRepository.findById(projectId).orElseThrow(
                        () -> new IllegalStateException("project " + projectId + " for rule " + rule.id() + " is missing"));
                delivery[0] = ruleDeliveries.of(new NotificationRuleWithChannel(current.id(), projectId, channel.id(),
                        current.name(), current.ruleType(), current.config(), true, current.cooldownMinutes(),
                        current.severity(), null, null, null, null, channel.name(), channel.channelType()));
                for (NotificationMessage raw : t.messages(cfg, project.name())) {
                    NotificationMessage msg = dispatch.prepare(delivery[0].rule, raw);
                    sending[0] = msg;
                    delivery[0].persist(channel, msg);
                    sending[0] = null;
                }
                return t;
            });
        } catch (Exception e) {
            if (sending[0] != null) {
                notificationHistoryService.record(delivery[0].rule, sending[0], NotificationHistoryService.FAILED,
                        Dispatch.message(e));
            }
            throw e;
        }
        if (done != null) {
            done.due.forEach(s -> cooldowns.record(dedupKey(rule.id(), s.key())));
            delivery[0].afterCommit();
        }
    }

    private static String dedupKey(int ruleId, String groupKey) {
        return Cooldowns.key(ruleId, "metric_series:" + groupKey);
    }

    /** What changed in one evaluation. {@code due} are the breaching series whose cooldown has passed. */
    static final class Transitions {
        List<SeriesValue> due = List.of();
        /** How many of {@code due} are past the notification limit. */
        int overflow;
        final List<SeriesValue> alerted = new ArrayList<>();
        boolean overflowAlerted;
        final List<SeriesValue> recovered = new ArrayList<>();
        final List<String> silenced = new ArrayList<>();
        boolean allClear;

        boolean isEmpty() {
            return alerted.isEmpty() && !overflowAlerted && recovered.isEmpty() && silenced.isEmpty() && !allClear;
        }

        List<NotificationMessage> messages(MetricRuleConfig cfg, String project) {
            List<NotificationMessage> out = new ArrayList<>();
            for (SeriesValue s : alerted) {
                out.add(Messages.metricThreshold(s.name(), s.value(), cfg.operator(), cfg.thresholdValue(), cfg.aggregation(),
                        cfg.lookbackMinutes(), project));
            }
            if (overflowAlerted) {
                out.add(Messages.metricThresholdOverflow(cfg.metricName(), overflow, cfg.operator(), cfg.thresholdValue(),
                        cfg.lookbackMinutes(), project));
            }
            for (SeriesValue s : recovered) {
                out.add(Messages.metricSeriesRecovered(s.name(), s.value(), cfg.operator(), cfg.thresholdValue(),
                        cfg.aggregation(), cfg.lookbackMinutes(), project));
            }
            silenced.forEach(name -> out.add(Messages.metricSeriesSilenced(name, project)));
            if (allClear) {
                out.add(Messages.metricThresholdOverflowRecovered(cfg.metricName(), cfg.operator(), cfg.thresholdValue(),
                        cfg.lookbackMinutes(), project));
            }
            return out;
        }
    }

    /**
     * Opens, repeats and closes the rule's alerts. An open alert is sent again only once the cooldown since its last notice
     * has passed; the row keeps that time, so neither a restart nor a second instance repeats it early.
     *
     * @param fresh the breaching series, most severe first
     */
    Transitions transition(int ruleId, MetricRuleConfig cfg, List<SeriesValue> series, List<SeriesValue> fresh,
            Duration cooldown, boolean truncated, Instant now) {
        Transitions t = new Transitions();
        List<NotificationRuleFiring> rows = notificationRuleFiringRepository.findByRule(ruleId);
        Map<String, NotificationRuleFiring> firing = new HashMap<>();
        rows.forEach(row -> firing.put(row.token(), row));

        t.due = fresh.stream().filter(s -> !cooling(firing.get(s.name()), now, cooldown)).toList();
        List<SeriesValue> notified = t.due.subList(0, Math.min(t.due.size(), MAX_NOTIFIED));
        t.overflow = t.due.size() - notified.size();
        for (SeriesValue s : notified) {
            if (open(ruleId, s.name(), firing, now)) {
                t.alerted.add(s);
            }
        }
        String overflowToken = overflowToken(cfg.metricName());
        if (t.overflow > 0 && !cooling(firing.get(overflowToken), now, cooldown)) {
            t.overflowAlerted = open(ruleId, overflowToken, firing, now);
        }
        // The "N more series" notice names no series, so it clears only once none breaches.
        if (firing.containsKey(overflowToken) && !truncated && series.stream().noneMatch(s -> unresolved(cfg, s))) {
            t.allClear = notificationRuleFiringRepository.delete(ruleId, overflowToken);
        }
        if (rows.isEmpty()) {
            return t;
        }

        // Two series can render the same name; the breaching one decides.
        Map<String, SeriesValue> reported = new HashMap<>();
        for (SeriesValue s : series) {
            SeriesValue previous = reported.get(s.name());
            if (previous == null || !unresolved(cfg, previous)) {
                reported.put(s.name(), s);
            }
        }
        for (NotificationRuleFiring row : rows) {
            if (row.token().equals(overflowToken)) {
                continue;
            }
            SeriesValue s = reported.get(row.token());
            boolean full = t.recovered.size() + t.silenced.size() == MAX_NOTIFIED;
            if (s != null && (unresolved(cfg, s) || full)) {
                if (row.silentSince() != null) {
                    notificationRuleFiringRepository.setSilentSince(ruleId, row.token(), null);
                }
                continue;
            }
            if (s == null) {
                if (truncated) {
                    continue;
                }
                if (row.silentSince() == null) {
                    notificationRuleFiringRepository.setSilentSince(ruleId, row.token(), now);
                    continue;
                }
                // Past the limit but over the batch size, it is closed on the next evaluation.
                if (Duration.between(row.silentSince(), now).compareTo(SILENCE_LIMIT) < 0 || full) {
                    continue;
                }
            }
            if (notificationRuleFiringRepository.delete(ruleId, row.token())) {
                if (s != null) {
                    t.recovered.add(s);
                } else {
                    t.silenced.add(row.token());
                }
            }
        }
        return t;
    }

    private static boolean unresolved(MetricRuleConfig cfg, SeriesValue s) {
        return s.insufficient() || cfg.breaches(s);
    }

    private static boolean cooling(NotificationRuleFiring row, Instant now, Duration cooldown) {
        return row != null && Duration.between(row.notifiedAt(), now).compareTo(cooldown) < 0;
    }

    private boolean open(int ruleId, String token, Map<String, NotificationRuleFiring> firing, Instant now) {
        if (firing.containsKey(token)) {
            notificationRuleFiringRepository.markNotified(ruleId, token, now);
            return true;
        }
        if (!notificationRuleFiringRepository.insert(ruleId, token, now)) {
            return false;
        }
        firing.put(token, new NotificationRuleFiring(0, ruleId, token, now, null, now));
        return true;
    }
}
