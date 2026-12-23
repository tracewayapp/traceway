package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationRule;
import com.tracewayapp.traceway.alerting.AlertReads.Window;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.telemetry.Impact;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** The rule types the evaluator polls every minute ({@code evaluator_polled*.go}). */
final class PolledRules {
    private PolledRules() {}

    interface Rule {
        EvalResult evaluate(NotificationRule rule, UUID projectId) throws Exception;
    }

    private static final double MIN_IMPACT = 0.25;

    static final Map<String, Rule> TYPES = Map.ofEntries(
            Map.entry("error_rate_threshold", PolledRules::errorRate),
            Map.entry("endpoint_p95_threshold", (r, p) -> endpointLatency(r, p, "P95", 0.95)),
            Map.entry("endpoint_p99_threshold", (r, p) -> endpointLatency(r, p, "P99", 0.99)),
            Map.entry("apdex_drop", PolledRules::apdexDrop),
            Map.entry("metric_threshold", PolledRules::metricThreshold),
            Map.entry("metric_release_regression", ReleaseRegression::evaluate),
            Map.entry("no_data", PolledRules::noData),
            Map.entry("error_count_threshold", PolledRules::errorCount),
            Map.entry("task_duration_threshold", PolledRules::taskDuration),
            Map.entry("task_failure_rate", PolledRules::taskFailureRate),
            Map.entry("throughput_drop", PolledRules::throughputDrop),
            Map.entry("endpoint_error_rate", PolledRules::endpointErrorRate),
            Map.entry("impact_score_critical", (r, p) -> impact(r, p, 0.75, "critical")),
            Map.entry("impact_score_high", (r, p) -> impact(r, p, 0.50, "high")),
            Map.entry("impact_score_medium", (r, p) -> impact(r, p, MIN_IMPACT, "medium")),
            Map.entry("slo_burn_rate", SloRules::burnRate),
            Map.entry("slo_budget_consumed", SloRules::budgetConsumed));

    static <T> T config(RawJson raw, Class<T> type, String ruleType) throws IOException {
        try {
            return RawJson.decode(raw, type);
        } catch (IOException e) {
            throw new IOException("invalid " + ruleType + " config: " + e.getMessage(), e);
        }
    }

    /** Empty when the project is gone. */
    static String projectName(UUID projectId) {
        try {
            return Db.transaction(tx -> ProjectRepository.get().findById(tx, projectId)).map(Project::name).orElse("");
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static int or(int value, int fallback) {
        return value <= 0 ? fallback : value;
    }

    private static Window last(UUID projectId, int minutes) {
        Instant now = Instant.now();
        return new Window(projectId, now.minus(Duration.ofMinutes(minutes)), now);
    }

    /** The configured name, or null when the rule watches all of them. */
    private static String only(String name) {
        return name == null || name.isEmpty() || name.equals("*") ? null : name;
    }

    /** ClickHouse answers NaN for a percentile of nothing, which never breaches. */
    static boolean latencyBreached(double valueMs, double thresholdMs) {
        return !Double.isNaN(valueMs) && valueMs >= thresholdMs;
    }

    private static EvalResult errorRate(NotificationRule rule, UUID projectId) throws Exception {
        record Config(double thresholdPercent, int lookbackMinutes, int minRequests) {}
        Config cfg = config(rule.config(), Config.class, "error_rate_threshold");
        int minutes = or(cfg.lookbackMinutes, 5);
        AlertReads.Requests r = AlertReads.get().requests(last(projectId, minutes), null);
        // Go divides 0 by 0 when neither a minimum nor a request exists, and NaN passes its threshold check.
        double rate = (double) r.errors() / r.total() * 100;
        return r.total() < cfg.minRequests || rate < cfg.thresholdPercent ? EvalResult.NOTHING
                : EvalResult.fired(Messages.errorRate(rate, cfg.thresholdPercent, minutes, projectName(projectId)));
    }

    private static EvalResult endpointLatency(NotificationRule rule, UUID projectId, String label, double quantile) throws Exception {
        record Config(String endpoint, double thresholdMs, int lookbackMinutes) {}
        Config cfg = config(rule.config(), Config.class, "endpoint_" + label.toLowerCase(Locale.ROOT) + "_threshold");
        int minutes = or(cfg.lookbackMinutes, 5);
        double value;
        try {
            value = AlertReads.get().endpointLatencyMs(last(projectId, minutes), only(cfg.endpoint), quantile);
        } catch (RuntimeException e) {
            value = 0;
        }
        return !latencyBreached(value, cfg.thresholdMs) ? EvalResult.NOTHING
                : EvalResult.fired(Messages.endpointLatency(label, value, cfg.thresholdMs,
                        only(cfg.endpoint) == null ? "all endpoints" : cfg.endpoint, minutes, projectName(projectId)));
    }

    private static EvalResult apdexDrop(NotificationRule rule, UUID projectId) throws Exception {
        record Config(double thresholdApdex, int lookbackMinutes, int minRequests) {}
        Config cfg = config(rule.config(), Config.class, "apdex_drop");
        int minutes = or(cfg.lookbackMinutes, 15);
        AlertReads.ApdexCounts c = AlertReads.get().apdex(last(projectId, minutes));
        double apdex = (c.satisfied() + c.tolerating() / 2.0) / c.total();
        return c.total() < cfg.minRequests || apdex >= cfg.thresholdApdex ? EvalResult.NOTHING
                : EvalResult.fired(Messages.apdexDrop(apdex, cfg.thresholdApdex, c.total(), minutes, projectName(projectId)));
    }

    private static EvalResult metricThreshold(NotificationRule rule, UUID projectId) throws Exception {
        MetricSeries.Config cfg = MetricSeries.Config.parse(rule.config());
        Instant now = Instant.now();
        MetricSeries.Scan scan = HistogramSeries.scan(cfg, projectId, now);
        if (scan == null) {
            List<MetricSeries.Series> series = AlertReads.get().metric(
                    new Window(projectId, now.minus(Duration.ofMinutes(cfg.lookbackMinutes())), now), cfg);
            scan = new MetricSeries.Scan(series, series.size() >= MetricSeries.MAX_SCANNED);
        }
        return MetricSeries.evaluate(rule, cfg, scan, projectId);
    }

    private static EvalResult noData(NotificationRule rule, UUID projectId) throws Exception {
        record Config(String dataType, int silenceMinutes) {}
        Config cfg = config(rule.config(), Config.class, "no_data");
        int minutes = or(cfg.silenceMinutes, 10);
        Instant threshold = Instant.now().minus(Duration.ofMinutes(minutes));
        String type = cfg.dataType == null ? "" : cfg.dataType;
        List<String> kinds = switch (type) {
            case "any" -> List.of("endpoints", "exceptions", "metrics", "tasks");
            case "endpoints", "exceptions", "metrics", "tasks" -> List.of(type);
            default -> throw new IllegalArgumentException("unknown data type: " + type);
        };
        for (String kind : kinds) {
            Instant at;
            try {
                at = AlertReads.get().lastSeen(projectId, kind);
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
        return EvalResult.fired(Messages.noData(type, minutes, projectName(projectId)));
    }

    private static EvalResult errorCount(NotificationRule rule, UUID projectId) throws Exception {
        record Config(long thresholdCount, int lookbackMinutes) {}
        Config cfg = config(rule.config(), Config.class, "error_count_threshold");
        int minutes = or(cfg.lookbackMinutes, 60);
        long count = AlertReads.get().exceptions(last(projectId, minutes));
        return count < cfg.thresholdCount ? EvalResult.NOTHING
                : EvalResult.fired(Messages.errorCount(count, cfg.thresholdCount, minutes, projectName(projectId)));
    }

    private static EvalResult taskDuration(NotificationRule rule, UUID projectId) throws Exception {
        record Config(String taskName, double thresholdMs, int lookbackMinutes) {}
        Config cfg = config(rule.config(), Config.class, "task_duration_threshold");
        int minutes = or(cfg.lookbackMinutes, 30);
        double p95 = AlertReads.get().taskDurationMs(last(projectId, minutes), only(cfg.taskName), 0.95);
        return !latencyBreached(p95, cfg.thresholdMs) ? EvalResult.NOTHING
                : EvalResult.fired(Messages.taskDuration(only(cfg.taskName) == null ? "all tasks" : cfg.taskName, p95,
                        cfg.thresholdMs, minutes, projectName(projectId)));
    }

    private static EvalResult taskFailureRate(NotificationRule rule, UUID projectId) throws Exception {
        record Config(String taskName, double thresholdPercent, int lookbackMinutes, int minExecutions) {}
        Config cfg = config(rule.config(), Config.class, "task_failure_rate");
        int minutes = or(cfg.lookbackMinutes, 60);
        Window w = last(projectId, minutes);
        long total = AlertReads.get().tasks(w, only(cfg.taskName));
        if (total < or(cfg.minExecutions, 5)) {
            return EvalResult.NOTHING;
        }
        long failed = AlertReads.get().failedTasks(w, only(cfg.taskName));
        double rate = (double) failed / total * 100;
        return rate < cfg.thresholdPercent ? EvalResult.NOTHING
                : EvalResult.fired(Messages.taskFailureRate(only(cfg.taskName) == null ? "all tasks" : cfg.taskName, rate,
                        cfg.thresholdPercent, failed, total, minutes, projectName(projectId)));
    }

    private static EvalResult throughputDrop(NotificationRule rule, UUID projectId) throws Exception {
        record Config(double dropPercent, int lookbackMinutes, int baselineWindowMinutes) {}
        Config cfg = config(rule.config(), Config.class, "throughput_drop");
        int minutes = or(cfg.lookbackMinutes, 15);
        int baselineMinutes = or(cfg.baselineWindowMinutes, 60);
        Window recent = last(projectId, minutes);
        Window before = new Window(projectId, recent.from().minus(Duration.ofMinutes(baselineMinutes)), recent.from());
        long current = AlertReads.get().requests(recent, null).total();
        long baseline = AlertReads.get().requests(before, null).total();
        if (baseline == 0) {
            return EvalResult.NOTHING;
        }
        double expected = (double) baseline * minutes / baselineMinutes;
        double drop = (1 - current / expected) * 100;
        return drop < cfg.dropPercent ? EvalResult.NOTHING
                : EvalResult.fired(Messages.throughputDrop(drop, current, expected, minutes, projectName(projectId)));
    }

    private static EvalResult endpointErrorRate(NotificationRule rule, UUID projectId) throws Exception {
        record Config(String endpoint, double thresholdPercent, int lookbackMinutes, int minRequests) {}
        Config cfg = config(rule.config(), Config.class, "endpoint_error_rate");
        String endpoint = cfg.endpoint == null ? "" : cfg.endpoint;
        AlertReads.Requests r = AlertReads.get().requests(last(projectId, or(cfg.lookbackMinutes, 10)), endpoint);
        double rate = (double) r.errors() / r.total() * 100;
        return r.total() < cfg.minRequests || rate < cfg.thresholdPercent ? EvalResult.NOTHING
                : EvalResult.fired(Messages.endpointErrorRate(endpoint, rate, cfg.thresholdPercent, projectName(projectId)));
    }

    private record CachedImpact(List<Impact.Input> endpoints, Instant at) {}

    private static final Map<String, CachedImpact> IMPACT_CACHE = new ConcurrentHashMap<>();

    private static List<Impact.Input> impactEndpoints(UUID projectId, int minRequests) {
        String key = projectId + ":" + minRequests;
        Instant now = Instant.now();
        CachedImpact cached = IMPACT_CACHE.get(key);
        if (cached != null && Duration.between(cached.at, now).toSeconds() < 30) {
            return cached.endpoints;
        }
        List<Impact.Input> endpoints = AlertReads.get().impact(projectId, minRequests, now).stream()
                .filter(e -> Impact.score(e) >= MIN_IMPACT).toList();
        IMPACT_CACHE.values().removeIf(c -> Duration.between(c.at, now).toMinutes() >= 5);
        IMPACT_CACHE.put(key, new CachedImpact(endpoints, now));
        return endpoints;
    }

    /** Fires for endpoints that crossed the line since the last evaluation; the first one only records them. */
    private static EvalResult impact(NotificationRule rule, UUID projectId, double threshold, String level) throws Exception {
        record Config(int minRequests) {}
        Config cfg = config(rule.config(), Config.class, "impact_score");
        List<Impact.Input> over = impactEndpoints(projectId, or(cfg.minRequests, 50)).stream()
                .filter(e -> Impact.score(e) >= threshold).toList();
        Set<String> names = new HashSet<>();
        over.forEach(e -> names.add(e.endpoint()));
        Set<String> previous = Cooldowns.IMPACT.put(Cooldowns.key(rule.id(), projectId.toString()), names);
        if (previous == null) {
            return EvalResult.NOTHING;
        }
        List<NotificationMessage> messages = new ArrayList<>();
        for (Impact.Input e : over) {
            if (!previous.contains(e.endpoint())) {
                messages.add(Messages.impactScore(level, e.endpoint(), Impact.score(e), Impact.reason(e), projectName(projectId)));
            }
        }
        return EvalResult.fired(messages);
    }
}
