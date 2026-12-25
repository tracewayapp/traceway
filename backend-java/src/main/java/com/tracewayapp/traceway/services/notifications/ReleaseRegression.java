package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.NotificationEmail;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.models.notifications.NotificationRule;
import com.tracewayapp.traceway.models.notifications.NotificationRuleState;
import com.tracewayapp.traceway.models.notifications.RuleType;
import com.tracewayapp.traceway.models.notifications.SeriesValue;
import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.models.telemetry.histogram.HistogramAggregation;
import com.tracewayapp.traceway.models.telemetry.histogram.HistogramPoint;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.HistogramReads;
import com.tracewayapp.traceway.repositories.transactional.NotificationRuleStateRepository;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;

import static com.tracewayapp.traceway.util.TextFormat.fixed;

/** {@code metric_release_regression}: the newest release against the busiest one before it. */
@Service
class ReleaseRegression {
    private static final Duration HISTORY = Duration.ofDays(7);
    private static final String OTHER = "other";
    /** A mix adjustment covering less of the new release's traffic says little about it. */
    private static final double MIN_MIX_COVERAGE = 0.5;
    /** What a staged rollout usually differs in from the release before it, whatever the code does. */
    private static final List<String> MIX_STRATA = List.of("device.form_factor", "os.name");
    private static final int MAX_REMEMBERED = 1000;

    private final ProjectNames projectNames;
    private final HistogramReads histogramReads;
    private final NotificationRuleStateRepository notificationRuleStateRepository;
    private final Db db;

    ReleaseRegression(ProjectNames projectNames, HistogramReads histogramReads,
            NotificationRuleStateRepository notificationRuleStateRepository, Db db) {
        this.projectNames = projectNames;
        this.histogramReads = histogramReads;
        this.notificationRuleStateRepository = notificationRuleStateRepository;
        this.db = db;
    }

    /**
     * @param aggregation      a percentile or avg; p75 by default, the web vitals convention
     * @param thresholdPercent how much worse the new release may be
     * @param groupBy          compares and fires per segment; without it the releases are compared as a whole, after the old
     *                         one got the device mix of the new one
     */
    record Config(String metricName, String aggregation, double thresholdPercent, long minCount, long lookbackMinutes,
                  Map<String, String> tags, List<String> groupBy) {
        Config {
            metricName = metricName == null ? "" : metricName;
            aggregation = aggregation == null || aggregation.isEmpty() ? "p75" : aggregation;
            thresholdPercent = thresholdPercent <= 0 ? 20 : thresholdPercent;
            minCount = minCount <= 0 ? 100 : minCount;
            lookbackMinutes = lookbackMinutes <= 0 ? 180 : lookbackMinutes;
            tags = tags == null ? Map.of() : tags;
            groupBy = groupBy == null ? List.of() : groupBy;
        }
    }

    /** One segment's recent observations of both releases; {@code previous} is null where only the new one was seen. */
    record Pair(Histogram newest, Histogram previous) {}

    record Comparison(String newest, String previous, Map<String, Pair> segments) {}

    record Finding(String segment, double current, double baseline) {}

    /** What the rule's state row remembers: the release last reported, and the segments reported for it. */
    record Notified(String release, List<String> segments) {}

    private static final class Release {
        final String name;
        Instant firstSeen;
        double count;
        final Map<String, Histogram> segments = new HashMap<>();

        Release(String name, Instant firstSeen) {
            this.name = name;
            this.firstSeen = firstSeen;
        }

        boolean enough(Config cfg) {
            return Distributions.merge(segments.values()).effectiveCount() >= cfg.minCount;
        }
    }

    EvalResult evaluate(NotificationRule rule, UUID projectId) throws Exception {
        Config cfg = RuleConfig.read(rule.config(), Config.class, RuleType.METRIC_RELEASE_REGRESSION);
        Comparison comparison = compare(cfg, projectId, Instant.now());
        if (comparison == null) {
            return EvalResult.NOTHING;
        }
        List<Finding> findings = new ArrayList<>();
        Mix mix = null;
        if (cfg.groupBy.isEmpty()) {
            mix = mix(comparison);
            Finding found = regressed(cfg, "", mix.newest, mix.previous);
            if (found != null) {
                findings.add(found);
            }
        } else {
            comparison.segments.forEach((segment, pair) -> {
                Finding found = regressed(cfg, segment, pair.newest, pair.previous);
                if (found != null) {
                    findings.add(found);
                }
            });
        }
        List<Finding> fresh = unnotified(rule.id(), comparison.newest, findings);
        if (fresh.isEmpty()) {
            return EvalResult.NOTHING;
        }
        String project = projectNames.of(projectId);
        boolean adjusted = mix != null && mix.adjusted;
        return EvalResult.fired(fresh.stream()
                .sorted(Comparator.comparingDouble((Finding f) -> -(f.current / f.baseline)).thenComparing(Finding::segment))
                .limit(MetricSeries.MAX_NOTIFIED)
                .map(f -> message(cfg, comparison, cfg.groupBy.isEmpty() ? "" : MetricSeries.label(cfg.groupBy, f.segment), f,
                        adjusted, project))
                .toList());
    }

    /**
     * The two releases to compare, or null. The newest is the one first seen last within a week, since version strings do not
     * sort but first appearances do. It is judged once it has {@code minCount} observations in the window, so the first
     * hundred users of a rollout decide, not the first three.
     */
    Comparison compare(Config cfg, UUID projectId, Instant now) {
        Instant to = now.minus(Distributions.LAG);
        Instant recentFrom = to.minus(Minutes.of(cfg.lookbackMinutes)).truncatedTo(ChronoUnit.HOURS);
        List<String> groupBy = Stream.concat(Stream.of("service.version"),
                (cfg.groupBy.isEmpty() ? MIX_STRATA : cfg.groupBy).stream()).toList();
        Map<String, Release> releases = new HashMap<>();
        histogramReads.query(new Window(projectId, to.minus(HISTORY), to), cfg.metricName, 60, cfg.tags, groupBy,
                SeriesValue.MAX_SCANNED).groups().forEach((key, points) -> {
                    String[] parts = key.split(SeriesValue.KEY_SEPARATOR, -1);
                    if (parts.length != groupBy.size() || parts[0].isEmpty() || parts[0].equals(OTHER)) {
                        return;
                    }
                    Instant first = points.getFirst().timestamp();
                    Release r = releases.computeIfAbsent(parts[0], name -> new Release(name, first));
                    if (first.isBefore(r.firstSeen)) {
                        r.firstSeen = first;
                    }
                    String segment = String.join(SeriesValue.KEY_SEPARATOR, Arrays.asList(parts).subList(1, parts.length));
                    for (HistogramPoint point : points) {
                        if (!point.timestamp().isBefore(recentFrom)) {
                            r.segments.computeIfAbsent(segment, s -> new Histogram()).merge(point.histogram());
                            r.count += point.histogram().count();
                        }
                    }
                });
        // First appearances are read by the hour. Two releases of the same hour, a hotfix right after its release, are told
        // apart by their version numbers.
        List<Release> ordered = releases.values().stream()
                .sorted(Comparator.comparing((Release r) -> r.firstSeen).reversed()
                        .thenComparing((a, b) -> compareVersions(b.name, a.name)).thenComparing(r -> r.name))
                .toList();
        if (ordered.size() < 2 || !ordered.getFirst().enough(cfg)) {
            return null;
        }
        Release previous = null;
        for (Release candidate : ordered.subList(1, ordered.size())) {
            if (candidate.enough(cfg) && (previous == null || candidate.count > previous.count)) {
                previous = candidate;
            }
        }
        if (previous == null) {
            return null;
        }
        Release newest = ordered.getFirst();
        Map<String, Pair> segments = new TreeMap<>();
        for (Map.Entry<String, Histogram> e : newest.segments.entrySet()) {
            segments.put(e.getKey(), new Pair(e.getValue(), previous.segments.get(e.getKey())));
        }
        return new Comparison(newest.name, previous.name, segments);
    }

    /** 0 for versions that cannot be compared. */
    static int compareVersions(String a, String b) {
        int[] left = versionParts(a);
        int[] right = versionParts(b);
        if (left == null || right == null) {
            return 0;
        }
        int n = Math.max(left.length, right.length);
        return Arrays.compare(Arrays.copyOf(left, n), Arrays.copyOf(right, n));
    }

    private static int[] versionParts(String version) {
        String v = version.strip();
        v = v.startsWith("v") ? v.substring(1) : v;
        int end = 0;
        while (end < v.length() && (v.charAt(end) == '.' || v.charAt(end) >= '0' && v.charAt(end) <= '9')) {
            end++;
        }
        try {
            return Arrays.stream(v.substring(0, end).replaceAll("^\\.+|\\.+$", "").split("\\.", -1))
                    .mapToInt(Integer::parseInt).toArray();
        } catch (NumberFormatException e) {
            return null;
        }
    }

    record Mix(Histogram newest, Histogram previous, boolean adjusted) {}

    /**
     * Weights each stratum of the old release to the share it has in the new one, so a rollout that reached phones first is
     * compared with the old release on phones. Compares them as they are when the shared strata cover too little.
     */
    static Mix mix(Comparison c) {
        Histogram newest = new Histogram();
        Histogram previous = new Histogram();
        double total = 0;
        for (Pair pair : c.segments.values()) {
            total += pair.newest.count();
            if (pair.previous != null && pair.previous.count() > 0) {
                newest.merge(pair.newest);
                previous.merge(pair.previous.scaled(pair.newest.count() / pair.previous.count()));
            }
        }
        if (total > 0 && newest.count() >= MIN_MIX_COVERAGE * total && c.segments.size() > 1) {
            return new Mix(newest, previous, true);
        }
        return new Mix(Distributions.merge(c.segments.values().stream().map(Pair::newest).toList()),
                Distributions.merge(c.segments.values().stream().map(Pair::previous).filter(h -> h != null).toList()), false);
    }

    /** A finding when the new release is worse by more than allowed and, for a percentile, by more than chance explains. */
    static Finding regressed(Config cfg, String segment, Histogram newest, Histogram previous) {
        if (previous == null || newest.effectiveCount() < cfg.minCount || previous.effectiveCount() < cfg.minCount) {
            return null;
        }
        double current = HistogramAggregation.of(newest, cfg.aggregation, 0);
        double baseline = HistogramAggregation.of(previous, cfg.aggregation, 0);
        if (baseline <= 0 || current <= baseline * (1 + cfg.thresholdPercent / 100)) {
            return null;
        }
        Double q = HistogramAggregation.quantile(cfg.aggregation);
        if (q != null) {
            double atLeast = newest.quantile(Math.max(0, q - spread(newest, q)));
            double atMost = previous.quantile(Math.min(1, q + spread(previous, q)));
            if (atLeast <= atMost) {
                return null;
            }
        }
        return new Finding(segment, current, baseline);
    }

    /** Half of the 95% confidence interval of a quantile's rank, from its binomial spread. */
    private static double spread(Histogram h, double q) {
        return 1.96 * Math.sqrt(q * (1 - q) / h.effectiveCount());
    }

    /**
     * Keeps the findings not yet reported for this release and records them. It is stored with the rule, so a restart does not
     * repeat a notification, and of several instances only the one whose write applies notifies.
     */
    private List<Finding> unnotified(int ruleId, String release, List<Finding> findings) {
        if (findings.isEmpty()) {
            return List.of();
        }
        String previous = db.transaction(() -> notificationRuleStateRepository.find(ruleId))
                .map(NotificationRuleState::detail).orElse("");
        List<String> reported = reported(previous, release);
        List<Finding> fresh = findings.stream().filter(f -> !reported.contains(f.segment)).toList();
        if (fresh.isEmpty()) {
            return fresh;
        }
        List<String> segments = Stream.concat(reported.stream(), fresh.stream().map(Finding::segment)).sorted()
                .limit(MAX_REMEMBERED).toList();
        String next = Json.encodeString(new Notified(release, segments));
        return db.transaction(() -> notificationRuleStateRepository.swapDetail(ruleId, previous, next, Instant.now()))
                ? fresh : List.of();
    }

    private static List<String> reported(String detail, String release) {
        try {
            Notified n = RawJson.decode(new RawJson(detail), Notified.class);
            return n.release.equals(release) && n.segments != null ? n.segments : List.of();
        } catch (JacksonException e) {
            return List.of();
        }
    }

    private static NotificationMessage message(Config cfg, Comparison c, String segment, Finding f, boolean adjusted,
                                               String project) {
        double change = 100 * (f.current - f.baseline) / f.baseline;
        String where = segment.isEmpty() ? "" : " for " + segment;
        String percent = fixed(change, 0) + "%";
        String headline = "Release " + c.newest + " has a " + cfg.metricName + " " + cfg.aggregation + " of "
                + fixed(f.current, 2) + where + ", " + percent + " worse than release " + c.previous + " ("
                + fixed(f.baseline, 2) + ") over the last " + NotificationEmail.windowPhrase(cfg.lookbackMinutes) + "."
                + (adjusted ? " The older release is weighted to the same mix of devices and operating systems." : "");
        return Messages.alert("[" + project + "] Release " + c.newest + " regressed " + cfg.metricName + where + " by " + percent,
                headline, change > 2 * cfg.thresholdPercent ? NotificationMessage.CRITICAL : NotificationMessage.WARNING,
                "/dashboards?preset=24h", cfg.metricName + ":release:" + c.newest + ":" + segment, project, "Release",
                c.newest + (segment.isEmpty() ? "" : " " + segment), cfg.aggregation + " " + fixed(f.current, 2),
                "at most " + fixed(cfg.thresholdPercent, 0) + "% above " + fixed(f.baseline, 2) + " (release " + c.previous + ")",
                cfg.lookbackMinutes);
    }
}
