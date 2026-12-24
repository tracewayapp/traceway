package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationChannel;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationRule;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationRuleFiring;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationRuleWithChannel;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.oncall.Escalator;
import com.tracewayapp.traceway.oncall.Pager;
import com.tracewayapp.traceway.outbox.Drain;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectRepository;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/**
 * {@code metric_series.go}: what a {@code metric_threshold} rule does with the series it read. A grouped rule keeps each
 * open alert in {@code notification_rule_firing}, keyed by series name, so it is closed after a restart too.
 */
@Singleton
final class MetricSeries {
    static final int MAX_NOTIFIED = 50;
    /** Series are read in group key order; a metric with more has the rest left unevaluated. */
    static final int MAX_SCANNED = 5000;
    /** A firing series silent this long, while others still report, is gone (a replaced pod, a removed host). */
    private static final Duration SILENCE_LIMIT = Duration.ofHours(1);
    static final String KEY_SEPARATOR = "\u001f";

    private final Cooldowns cooldowns;
    private final NotificationRuleRepository notificationRuleRepository;
    private final NotificationChannelRepository notificationChannelRepository;
    private final ProjectRepository projectRepository;
    private final NotificationRuleFiringRepository notificationRuleFiringRepository;
    private final ProjectNames projectNames;
    private final Db db;
    private final Dispatch dispatch;
    private final Drain drain;
    private final Escalator escalator;
    private final Pager pager;

    @Inject
    MetricSeries(Cooldowns cooldowns, NotificationRuleRepository notificationRuleRepository,
            NotificationChannelRepository notificationChannelRepository, ProjectRepository projectRepository,
            NotificationRuleFiringRepository notificationRuleFiringRepository, ProjectNames projectNames, Db db,
            Dispatch dispatch, Drain drain, Escalator escalator, Pager pager) {
        this.cooldowns = cooldowns;
        this.notificationRuleRepository = notificationRuleRepository;
        this.notificationChannelRepository = notificationChannelRepository;
        this.projectRepository = projectRepository;
        this.notificationRuleFiringRepository = notificationRuleFiringRepository;
        this.projectNames = projectNames;
        this.db = db;
        this.dispatch = dispatch;
        this.drain = drain;
        this.escalator = escalator;
        this.pager = pager;
    }

    /**
     * @param minCount      for distributions: the observations a series needs before it is judged
     * @param goodThreshold for distributions: the limit {@code good_ratio} counts under
     */
    record Config(String metricName, String operator, double thresholdValue, String aggregation, long lookbackMinutes,
                  Map<String, String> tags, List<String> groupBy, long minCount, double goodThreshold) {
        Config {
            metricName = metricName == null ? "" : metricName;
            operator = operator == null ? "" : operator;
            aggregation = aggregation == null ? "" : aggregation;
            lookbackMinutes = lookbackMinutes <= 0 ? 5 : lookbackMinutes;
            tags = tags == null ? Map.of() : tags;
            groupBy = groupBy == null ? List.of() : groupBy;
        }

        static Config parse(RawJson raw) throws IOException {
            return RuleConfig.read(raw, Config.class, "metric_threshold");
        }

        boolean breaches(Series s) {
            return !s.insufficient && switch (operator) {
                case "gt" -> s.value > thresholdValue;
                case "gte" -> s.value >= thresholdValue;
                case "lt" -> s.value < thresholdValue;
                case "lte" -> s.value <= thresholdValue;
                case "eq" -> s.value == thresholdValue;
                default -> false;
            };
        }
    }

    /**
     * @param insufficient the distribution reported, but too little to be judged
     * @param name         the series as notifications show it, which is also its dedup token
     */
    record Series(String key, double value, boolean insufficient, String name) {
        Series(String key, double value) {
            this(key, value, false, "");
        }
    }

    record Scan(List<Series> series, boolean truncated) {}

    /** True when the rule keeps its cooldown per series, so one breaching series cannot silence another. */
    static boolean isPerSeries(String ruleType, RawJson config) {
        // A release comparison fires once per release and segment, and keeps that itself.
        if (ruleType.equals("metric_release_regression")) {
            return true;
        }
        record Groups(List<String> groupBy) {}
        if (!ruleType.equals("metric_threshold")) {
            return false;
        }
        try {
            List<String> groupBy = RawJson.decode(config, Groups.class).groupBy;
            return groupBy != null && !groupBy.isEmpty();
        } catch (IOException e) {
            return false;
        }
    }

    static String label(List<String> groupBy, String key) {
        if (groupBy.isEmpty()) {
            return "";
        }
        String[] values = key.split(KEY_SEPARATOR, -1);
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

    EvalResult evaluate(NotificationRule rule, Config cfg, Scan scan, UUID projectId) throws Exception {
        if (cfg.groupBy.isEmpty()) {
            for (Series s : scan.series) {
                if (cfg.breaches(s)) {
                    return EvalResult.fired(Messages.metricThreshold(cfg.metricName, s.value, cfg.operator, cfg.thresholdValue,
                            cfg.aggregation, cfg.lookbackMinutes, projectNames.of(projectId)));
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

    private void grouped(NotificationRule rule, Config cfg, Scan scan, UUID projectId) throws Exception {
        List<Series> series = scan.series.stream()
                .map(s -> new Series(s.key, s.value, s.insufficient, cfg.metricName + label(cfg.groupBy, s.key))).toList();
        Duration cooldown = Minutes.of(rule.cooldownMinutes());
        List<Series> fresh = series.stream()
                .filter(s -> cfg.breaches(s) && !cooldowns.isDuplicate(dedupKey(rule.id(), s.key), cooldown))
                .sorted(Comparator.comparingDouble((Series s) -> -Math.abs(s.value - cfg.thresholdValue)).thenComparing(Series::key))
                .toList();
        RuleDelivery[] delivery = new RuleDelivery[1];
        NotificationMessage[] sending = new NotificationMessage[1];
        // An edit, a failed enqueue or a restart must never separate a page or outbox row from the state that will close it.
        Transitions done;
        try {
            done = db.transaction(tx -> {
                NotificationRule current = notificationRuleRepository.findByIdForUpdate(tx, rule.id()).orElse(null);
                if (current == null || !current.enabled() || !current.updatedAt().equals(rule.updatedAt())
                        || (current.snoozedUntil() != null && current.snoozedUntil().isAfter(Instant.now()))) {
                    return null;
                }
                NotificationChannel channel = notificationChannelRepository.findById(tx, current.channelId()).orElse(null);
                if (channel == null || !channel.enabled()) {
                    return null;
                }
                Transitions t = transition(tx, rule.id(), cfg, series, fresh, cooldown, scan.truncated, Instant.now());
                if (t.isEmpty()) {
                    return null;
                }
                Project project = projectRepository.findById(tx, projectId).orElseThrow(
                        () -> new IllegalStateException("project " + projectId + " for rule " + rule.id() + " is missing"));
                delivery[0] = new RuleDelivery(dispatch, drain, escalator, pager,
                        new NotificationRuleWithChannel(current.id(), projectId, channel.id(),
                        current.name(), current.ruleType(), current.config(), true, current.cooldownMinutes(),
                        current.severity(), null, null, null, null, channel.name(), channel.channelType()));
                for (NotificationMessage raw : t.messages(cfg, project.name())) {
                    NotificationMessage msg = dispatch.prepare(delivery[0].rule, raw);
                    sending[0] = msg;
                    delivery[0].persist(tx, channel, msg);
                    sending[0] = null;
                }
                return t;
            });
        } catch (Exception e) {
            if (sending[0] != null) {
                dispatch.record(delivery[0].rule, sending[0], "failed", Dispatch.message(e));
            }
            throw e;
        }
        if (done != null) {
            done.due.forEach(s -> cooldowns.record(dedupKey(rule.id(), s.key)));
            delivery[0].afterCommit();
        }
    }

    private static String dedupKey(int ruleId, String groupKey) {
        return Cooldowns.key(ruleId, "metric_series:" + groupKey);
    }

    /** What changed in one evaluation. {@code due} are the breaching series whose cooldown has passed. */
    static final class Transitions {
        List<Series> due = List.of();
        /** How many of {@code due} are past the notification limit. */
        int overflow;
        final List<Series> alerted = new ArrayList<>();
        boolean overflowAlerted;
        final List<Series> recovered = new ArrayList<>();
        final List<String> silenced = new ArrayList<>();
        boolean allClear;

        boolean isEmpty() {
            return alerted.isEmpty() && !overflowAlerted && recovered.isEmpty() && silenced.isEmpty() && !allClear;
        }

        List<NotificationMessage> messages(Config cfg, String project) {
            List<NotificationMessage> out = new ArrayList<>();
            for (Series s : alerted) {
                out.add(Messages.metricThreshold(s.name, s.value, cfg.operator, cfg.thresholdValue, cfg.aggregation,
                        cfg.lookbackMinutes, project));
            }
            if (overflowAlerted) {
                out.add(Messages.metricThresholdOverflow(cfg.metricName, overflow, cfg.operator, cfg.thresholdValue,
                        cfg.lookbackMinutes, project));
            }
            for (Series s : recovered) {
                out.add(Messages.metricSeriesRecovered(s.name, s.value, cfg.operator, cfg.thresholdValue, cfg.aggregation,
                        cfg.lookbackMinutes, project));
            }
            silenced.forEach(name -> out.add(Messages.metricSeriesSilenced(name, project)));
            if (allClear) {
                out.add(Messages.metricThresholdOverflowRecovered(cfg.metricName, cfg.operator, cfg.thresholdValue,
                        cfg.lookbackMinutes, project));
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
    Transitions transition(Handle tx, int ruleId, Config cfg, List<Series> series, List<Series> fresh,
                                  Duration cooldown, boolean truncated, Instant now) {
        NotificationRuleFiringRepository repo = notificationRuleFiringRepository;
        Transitions t = new Transitions();
        List<NotificationRuleFiring> rows = repo.findByRule(tx, ruleId);
        Map<String, NotificationRuleFiring> firing = new HashMap<>();
        rows.forEach(row -> firing.put(row.token(), row));

        t.due = fresh.stream().filter(s -> !cooling(firing.get(s.name), now, cooldown)).toList();
        List<Series> notified = t.due.subList(0, Math.min(t.due.size(), MAX_NOTIFIED));
        t.overflow = t.due.size() - notified.size();
        for (Series s : notified) {
            if (open(tx, ruleId, s.name, firing, now)) {
                t.alerted.add(s);
            }
        }
        String overflowToken = overflowToken(cfg.metricName);
        if (t.overflow > 0 && !cooling(firing.get(overflowToken), now, cooldown)) {
            t.overflowAlerted = open(tx, ruleId, overflowToken, firing, now);
        }
        // The "N more series" notice names no series, so it clears only once none breaches.
        if (firing.containsKey(overflowToken) && !truncated && series.stream().noneMatch(s -> unresolved(cfg, s))) {
            t.allClear = repo.delete(tx, ruleId, overflowToken);
        }
        if (rows.isEmpty()) {
            return t;
        }

        // Two series can render the same name; the breaching one decides.
        Map<String, Series> reported = new HashMap<>();
        for (Series s : series) {
            Series previous = reported.get(s.name);
            if (previous == null || !unresolved(cfg, previous)) {
                reported.put(s.name, s);
            }
        }
        for (NotificationRuleFiring row : rows) {
            if (row.token().equals(overflowToken)) {
                continue;
            }
            Series s = reported.get(row.token());
            boolean full = t.recovered.size() + t.silenced.size() == MAX_NOTIFIED;
            if (s != null && (unresolved(cfg, s) || full)) {
                if (row.silentSince() != null) {
                    repo.setSilentSince(tx, ruleId, row.token(), null);
                }
                continue;
            }
            if (s == null) {
                if (truncated) {
                    continue;
                }
                if (row.silentSince() == null) {
                    repo.setSilentSince(tx, ruleId, row.token(), now);
                    continue;
                }
                // Past the limit but over the batch size, it is closed on the next evaluation.
                if (Duration.between(row.silentSince(), now).compareTo(SILENCE_LIMIT) < 0 || full) {
                    continue;
                }
            }
            if (repo.delete(tx, ruleId, row.token())) {
                if (s != null) {
                    t.recovered.add(s);
                } else {
                    t.silenced.add(row.token());
                }
            }
        }
        return t;
    }

    private static boolean unresolved(Config cfg, Series s) {
        return s.insufficient || cfg.breaches(s);
    }

    private static boolean cooling(NotificationRuleFiring row, Instant now, Duration cooldown) {
        return row != null && Duration.between(row.notifiedAt(), now).compareTo(cooldown) < 0;
    }

    private boolean open(Handle tx, int ruleId, String token, Map<String, NotificationRuleFiring> firing, Instant now) {
        if (firing.containsKey(token)) {
            notificationRuleFiringRepository.markNotified(tx, ruleId, token, now);
            return true;
        }
        if (!notificationRuleFiringRepository.insert(tx, ruleId, token, now)) {
            return false;
        }
        firing.put(token, new NotificationRuleFiring(0, ruleId, token, now, null, now));
        return true;
    }
}
