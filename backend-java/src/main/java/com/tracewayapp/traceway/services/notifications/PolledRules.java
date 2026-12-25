package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.models.notifications.MetricRuleConfig;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.models.notifications.NotificationRule;
import com.tracewayapp.traceway.models.notifications.RuleType;
import com.tracewayapp.traceway.models.notifications.SeriesValue;
import com.tracewayapp.traceway.models.telemetry.Impact;
import com.tracewayapp.traceway.repositories.telemetry.AlertReads;
import com.tracewayapp.traceway.repositories.telemetry.AlertReads.Window;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;

/** The rule types the evaluator polls every minute. */
@Service
class PolledRules {
    interface Rule {
        EvalResult evaluate(NotificationRule rule, UUID projectId) throws Exception;
    }

    private static final double MIN_IMPACT = 0.25;

    private final AlertReads alertReads;
    private final Distributions distributions;
    private final Cooldowns cooldowns;
    private final ReleaseRegression releaseRegression;
    private final SloRules sloRules;
    private final ProjectNames projectNames;
    private final MetricSeries metricSeries;
    final Map<String, Rule> types;

    private static long or(long value, long fallback) {
        return value <= 0 ? fallback : value;
    }

    private static Window last(UUID projectId, long minutes) {
        Instant now = Instant.now();
        return new Window(projectId, now.minus(Minutes.of(minutes)), now);
    }

    /** The configured name, or null when the rule watches all of them. */
    private static String only(String name) {
        return name == null || name.isEmpty() || name.equals("*") ? null : name;
    }

    /** ClickHouse answers NaN for a percentile of nothing, which never breaches. */
    static boolean latencyBreached(double valueMs, double thresholdMs) {
        return !Double.isNaN(valueMs) && valueMs >= thresholdMs;
    }

    private EvalResult errorRate(NotificationRule rule, UUID projectId) throws Exception {
        record Config(double thresholdPercent, long lookbackMinutes, long minRequests) {}
        Config cfg = RuleConfig.read(rule.config(), Config.class, RuleType.ERROR_RATE_THRESHOLD);
        long minutes = or(cfg.lookbackMinutes, 5);
        AlertReads.Requests r = alertReads.requests(last(projectId, minutes), null);
        // Go divides 0 by 0 when neither a minimum nor a request exists, and NaN passes its threshold check.
        double rate = (double) r.errors() / r.total() * 100;
        return r.total() < cfg.minRequests || rate < cfg.thresholdPercent ? EvalResult.NOTHING
                : EvalResult.fired(Messages.errorRate(rate, cfg.thresholdPercent, minutes, projectNames.of(projectId)));
    }

    private EvalResult endpointLatency(NotificationRule rule, UUID projectId, String label, double quantile) throws Exception {
        record Config(String endpoint, double thresholdMs, long lookbackMinutes) {}
        Config cfg = RuleConfig.read(rule.config(), Config.class, "endpoint_" + label.toLowerCase(Locale.ROOT) + "_threshold");
        long minutes = or(cfg.lookbackMinutes, 5);
        double value;
        try {
            value = alertReads.endpointLatencyMs(last(projectId, minutes), only(cfg.endpoint), quantile);
        } catch (RuntimeException e) {
            value = 0;
        }
        return !latencyBreached(value, cfg.thresholdMs) ? EvalResult.NOTHING
                : EvalResult.fired(Messages.endpointLatency(label, value, cfg.thresholdMs,
                        only(cfg.endpoint) == null ? "all endpoints" : cfg.endpoint, minutes, projectNames.of(projectId)));
    }

    private EvalResult apdexDrop(NotificationRule rule, UUID projectId) throws Exception {
        record Config(double thresholdApdex, long lookbackMinutes, long minRequests) {}
        Config cfg = RuleConfig.read(rule.config(), Config.class, RuleType.APDEX_DROP);
        long minutes = or(cfg.lookbackMinutes, 15);
        AlertReads.ApdexCounts c = alertReads.apdex(last(projectId, minutes));
        double apdex = (c.satisfied() + c.tolerating() / 2.0) / c.total();
        return c.total() < cfg.minRequests || apdex >= cfg.thresholdApdex ? EvalResult.NOTHING
                : EvalResult.fired(Messages.apdexDrop(apdex, cfg.thresholdApdex, c.total(), minutes, projectNames.of(projectId)));
    }

    private EvalResult metricThreshold(NotificationRule rule, UUID projectId) throws Exception {
        MetricRuleConfig cfg = MetricSeries.config(rule.config());
        Instant now = Instant.now();
        MetricSeries.Scan scan = distributions.scan(cfg, projectId, now);
        if (scan == null) {
            List<SeriesValue> series = alertReads.metric(
                    new Window(projectId, now.minus(Minutes.of(cfg.lookbackMinutes())), now), cfg);
            scan = new MetricSeries.Scan(series, series.size() >= SeriesValue.MAX_SCANNED);
        }
        return metricSeries.evaluate(rule, cfg, scan, projectId);
    }

    private EvalResult noData(NotificationRule rule, UUID projectId) throws Exception {
        record Config(String dataType, long silenceMinutes) {}
        Config cfg = RuleConfig.read(rule.config(), Config.class, RuleType.NO_DATA);
        long minutes = or(cfg.silenceMinutes, 10);
        Instant threshold = Instant.now().minus(Minutes.of(minutes));
        String type = cfg.dataType == null ? "" : cfg.dataType;
        List<String> kinds = switch (type) {
            case "any" -> List.of("endpoints", "exceptions", "metrics", "tasks");
            case "endpoints", "exceptions", "metrics", "tasks" -> List.of(type);
            default -> throw new IllegalArgumentException("unknown data type: " + type);
        };
        for (String kind : kinds) {
            Instant at;
            try {
                at = alertReads.lastSeen(projectId, kind);
            } catch (RuntimeException e) {
                // One unreadable table among several says nothing about the others.
                if (kinds.size() > 1) {
                    continue;
                }
                throw e;
            }
            if (at != null && at.isAfter(threshold)) {
                return EvalResult.NOTHING;
            }
        }
        return EvalResult.fired(Messages.noData(type, minutes, projectNames.of(projectId)));
    }

    private EvalResult errorCount(NotificationRule rule, UUID projectId) throws Exception {
        record Config(long thresholdCount, long lookbackMinutes) {}
        Config cfg = RuleConfig.read(rule.config(), Config.class, RuleType.ERROR_COUNT_THRESHOLD);
        long minutes = or(cfg.lookbackMinutes, 60);
        long count = alertReads.exceptions(last(projectId, minutes));
        return count < cfg.thresholdCount ? EvalResult.NOTHING
                : EvalResult.fired(Messages.errorCount(count, cfg.thresholdCount, minutes, projectNames.of(projectId)));
    }

    private EvalResult taskDuration(NotificationRule rule, UUID projectId) throws Exception {
        record Config(String taskName, double thresholdMs, long lookbackMinutes) {}
        Config cfg = RuleConfig.read(rule.config(), Config.class, RuleType.TASK_DURATION_THRESHOLD);
        long minutes = or(cfg.lookbackMinutes, 30);
        double p95 = alertReads.taskDurationMs(last(projectId, minutes), only(cfg.taskName), 0.95);
        return !latencyBreached(p95, cfg.thresholdMs) ? EvalResult.NOTHING
                : EvalResult.fired(Messages.taskDuration(only(cfg.taskName) == null ? "all tasks" : cfg.taskName, p95,
                        cfg.thresholdMs, minutes, projectNames.of(projectId)));
    }

    private EvalResult taskFailureRate(NotificationRule rule, UUID projectId) throws Exception {
        record Config(String taskName, double thresholdPercent, long lookbackMinutes, long minExecutions) {}
        Config cfg = RuleConfig.read(rule.config(), Config.class, RuleType.TASK_FAILURE_RATE);
        long minutes = or(cfg.lookbackMinutes, 60);
        Window w = last(projectId, minutes);
        long total = alertReads.tasks(w, only(cfg.taskName));
        if (total < or(cfg.minExecutions, 5)) {
            return EvalResult.NOTHING;
        }
        long failed = alertReads.failedTasks(w, only(cfg.taskName));
        double rate = (double) failed / total * 100;
        return rate < cfg.thresholdPercent ? EvalResult.NOTHING
                : EvalResult.fired(Messages.taskFailureRate(only(cfg.taskName) == null ? "all tasks" : cfg.taskName, rate,
                        cfg.thresholdPercent, failed, total, minutes, projectNames.of(projectId)));
    }

    private EvalResult throughputDrop(NotificationRule rule, UUID projectId) throws Exception {
        record Config(double dropPercent, long lookbackMinutes, long baselineWindowMinutes) {}
        Config cfg = RuleConfig.read(rule.config(), Config.class, RuleType.THROUGHPUT_DROP);
        long minutes = or(cfg.lookbackMinutes, 15);
        long baselineMinutes = or(cfg.baselineWindowMinutes, 60);
        Window recent = last(projectId, minutes);
        Window before = new Window(projectId, recent.from().minus(Minutes.of(baselineMinutes)), recent.from());
        long current = alertReads.requests(recent, null).total();
        long baseline = alertReads.requests(before, null).total();
        if (baseline == 0) {
            return EvalResult.NOTHING;
        }
        double expected = (double) baseline * minutes / baselineMinutes;
        double drop = (1 - current / expected) * 100;
        return drop < cfg.dropPercent ? EvalResult.NOTHING
                : EvalResult.fired(Messages.throughputDrop(drop, current, expected, minutes, projectNames.of(projectId)));
    }

    private EvalResult endpointErrorRate(NotificationRule rule, UUID projectId) throws Exception {
        record Config(String endpoint, double thresholdPercent, long lookbackMinutes, long minRequests) {}
        Config cfg = RuleConfig.read(rule.config(), Config.class, RuleType.ENDPOINT_ERROR_RATE);
        String endpoint = cfg.endpoint == null ? "" : cfg.endpoint;
        AlertReads.Requests r = alertReads.requests(last(projectId, or(cfg.lookbackMinutes, 10)), endpoint);
        double rate = (double) r.errors() / r.total() * 100;
        return r.total() < cfg.minRequests || rate < cfg.thresholdPercent ? EvalResult.NOTHING
                : EvalResult.fired(Messages.endpointErrorRate(endpoint, rate, cfg.thresholdPercent, projectNames.of(projectId)));
    }

    private record CachedImpact(List<Impact.Input> endpoints, Instant at) {}

    private final Map<String, CachedImpact> impactCache = new ConcurrentHashMap<>();

    PolledRules(AlertReads alertReads, Distributions distributions, Cooldowns cooldowns, ReleaseRegression releaseRegression,
            SloRules sloRules, ProjectNames projectNames, MetricSeries metricSeries) {
        this.alertReads = alertReads;
        this.distributions = distributions;
        this.cooldowns = cooldowns;
        this.releaseRegression = releaseRegression;
        this.sloRules = sloRules;
        this.projectNames = projectNames;
        this.metricSeries = metricSeries;
        types = Map.ofEntries(
            Map.entry(RuleType.ERROR_RATE_THRESHOLD, this::errorRate),
            Map.entry(RuleType.ENDPOINT_P95_THRESHOLD, (r, p) -> endpointLatency(r, p, "P95", 0.95)),
            Map.entry(RuleType.ENDPOINT_P99_THRESHOLD, (r, p) -> endpointLatency(r, p, "P99", 0.99)),
            Map.entry(RuleType.APDEX_DROP, this::apdexDrop),
            Map.entry(RuleType.METRIC_THRESHOLD, this::metricThreshold),
            Map.entry(RuleType.METRIC_RELEASE_REGRESSION, releaseRegression::evaluate),
            Map.entry(RuleType.NO_DATA, this::noData),
            Map.entry(RuleType.ERROR_COUNT_THRESHOLD, this::errorCount),
            Map.entry(RuleType.TASK_DURATION_THRESHOLD, this::taskDuration),
            Map.entry(RuleType.TASK_FAILURE_RATE, this::taskFailureRate),
            Map.entry(RuleType.THROUGHPUT_DROP, this::throughputDrop),
            Map.entry(RuleType.ENDPOINT_ERROR_RATE, this::endpointErrorRate),
            Map.entry(RuleType.IMPACT_SCORE_CRITICAL, (r, p) -> impact(r, p, 0.75, "critical")),
            Map.entry(RuleType.IMPACT_SCORE_HIGH, (r, p) -> impact(r, p, 0.50, "high")),
            Map.entry(RuleType.IMPACT_SCORE_MEDIUM, (r, p) -> impact(r, p, MIN_IMPACT, "medium")),
            Map.entry(RuleType.SLO_BURN_RATE, sloRules::burnRate),
            Map.entry(RuleType.SLO_BUDGET_CONSUMED, sloRules::budgetConsumed));
    }

    private List<Impact.Input> impactEndpoints(UUID projectId, long minRequests) {
        String key = projectId + ":" + minRequests;
        Instant now = Instant.now();
        CachedImpact cached = impactCache.get(key);
        if (cached != null && Duration.between(cached.at, now).toSeconds() < 30) {
            return cached.endpoints;
        }
        List<Impact.Input> endpoints = alertReads.impact(projectId, minRequests, now).stream()
                .filter(e -> Impact.score(e) >= MIN_IMPACT).toList();
        impactCache.values().removeIf(c -> Duration.between(c.at, now).toMinutes() >= 5);
        impactCache.put(key, new CachedImpact(endpoints, now));
        return endpoints;
    }

    /** Fires for endpoints that crossed the line since the last evaluation; the first one only records them. */
    private EvalResult impact(NotificationRule rule, UUID projectId, double threshold, String level) throws Exception {
        record Config(long minRequests) {}
        Config cfg = RuleConfig.read(rule.config(), Config.class, "impact_score");
        List<Impact.Input> over = impactEndpoints(projectId, or(cfg.minRequests, 50)).stream()
                .filter(e -> Impact.score(e) >= threshold).toList();
        Set<String> names = new HashSet<>();
        over.forEach(e -> names.add(e.endpoint()));
        Set<String> previous = cooldowns.impact.put(Cooldowns.key(rule.id(), projectId.toString()), names);
        if (previous == null) {
            return EvalResult.NOTHING;
        }
        Map<NotificationMessage, String> alerts = new LinkedHashMap<>();
        for (Impact.Input e : over) {
            if (!previous.contains(e.endpoint())) {
                alerts.put(Messages.impactScore(level, e.endpoint(), Impact.score(e), Impact.reason(e),
                        projectNames.of(projectId)), e.endpoint());
            }
        }
        return EvalResult.fired(List.copyOf(alerts.keySet())).ifUnscheduled(alert -> names.remove(alerts.get(alert)));
    }
}
