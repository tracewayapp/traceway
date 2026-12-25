package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.RuleType;
import com.tracewayapp.traceway.util.Strings;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;

import static com.tracewayapp.traceway.util.Quoting.quote;

/** {@code validateRuleConfig}: the rule types whose configuration is checked when a rule is saved. */
@Service
public class RuleConfigs {
    private static final Set<String> PERCENTILES = Set.of("p50", "p75", "p90", "p95", "p99");
    private static final Set<String> POINT_AGGREGATIONS =
            Set.of("", "avg", "max", "min", "sum", "count", "last", "good_ratio");
    private static final int MAX_TAG_FILTERS = 20;
    private static final int MAX_GROUP_BY = 5;
    private static final int MAX_RELEASE_GROUP_BY = 2;

    private final SloRules sloRules;

    RuleConfigs(SloRules sloRules) {
        this.sloRules = sloRules;
    }

    private record Release(String metricName, String aggregation, double thresholdPercent, List<String> groupBy) {}

    private record Metric(String aggregation, Map<String, String> tags, List<String> groupBy) {}

    private record BurnRate(long sloId, long longWindowMinutes, long shortWindowMinutes, double burnRateThreshold) {}

    private record Budget(long sloId, double consumedPercent) {}

    /** What is wrong, or null. */
    public String problem(UUID projectId, String type, RawJson config) {
        try {
            return switch (type) {
                case RuleType.METRIC_RELEASE_REGRESSION -> release(RawJson.decode(config, Release.class));
                case RuleType.METRIC_THRESHOLD -> metric(RawJson.decode(config, Metric.class));
                case RuleType.SLO_BURN_RATE -> burnRate(projectId, RawJson.decode(config, BurnRate.class));
                case RuleType.SLO_BUDGET_CONSUMED -> {
                    Budget b = RawJson.decode(config, Budget.class);
                    yield b.consumedPercent <= 0 || b.consumedPercent > 100
                            ? "Budget consumed must be between 1 and 100 percent." : slo(projectId, b.sloId);
                }
                default -> null;
            };
        } catch (JacksonException e) {
            return "The rule configuration is not valid JSON.";
        }
    }

    private static boolean blank(String s) {
        return s == null || Strings.trimSpace(s).isEmpty();
    }

    private static String release(Release r) {
        if (blank(r.metricName)) {
            return "Choose the metric to compare between releases.";
        }
        if (!r.aggregation.isEmpty() && !r.aggregation.equals("avg") && !PERCENTILES.contains(r.aggregation)) {
            return "A release comparison uses a percentile or the average.";
        }
        if (r.thresholdPercent < 0 || r.thresholdPercent > 1000) {
            return "The allowed regression must be between 0 and 1000 percent.";
        }
        List<String> groupBy = r.groupBy == null ? List.of() : r.groupBy;
        if (groupBy.size() > MAX_RELEASE_GROUP_BY) {
            return "A release comparison can be split by at most " + MAX_RELEASE_GROUP_BY + " dimensions.";
        }
        return groupBy.stream().anyMatch(k -> blank(k) || k.equals("service.version"))
                ? "Split a release comparison by a dimension other than the release." : null;
    }

    private static String metric(Metric m) {
        if (!POINT_AGGREGATIONS.contains(m.aggregation) && !PERCENTILES.contains(m.aggregation)) {
            return "Unknown aggregation " + quote(m.aggregation) + ".";
        }
        Map<String, String> tags = m.tags == null ? Map.of() : m.tags;
        if (tags.size() > MAX_TAG_FILTERS) {
            return "A metric rule can filter on at most " + MAX_TAG_FILTERS + " tags.";
        }
        if (tags.entrySet().stream().anyMatch(t -> blank(t.getKey()) || blank(t.getValue()))) {
            return "Every tag filter needs a key and a value.";
        }
        List<String> groupBy = m.groupBy == null ? List.of() : m.groupBy;
        if (groupBy.size() > MAX_GROUP_BY) {
            return "A metric rule can group by at most " + MAX_GROUP_BY + " tags.";
        }
        Set<String> seen = new HashSet<>();
        for (String key : groupBy) {
            if (blank(key)) {
                return "Group by tag keys cannot be empty.";
            }
            if (!seen.add(key)) {
                return "The tag " + quote(key) + " is listed twice in group by.";
            }
        }
        return null;
    }

    private String burnRate(UUID projectId, BurnRate b) {
        if (b.longWindowMinutes < 5 || b.longWindowMinutes > 10080) {
            return "Long window must be between 5 minutes and 7 days.";
        }
        if (b.shortWindowMinutes < 1 || b.shortWindowMinutes >= b.longWindowMinutes) {
            return "Short window must be at least 1 minute and shorter than the long window.";
        }
        return b.burnRateThreshold <= 0 ? "Burn rate threshold must be above 0." : slo(projectId, b.sloId);
    }

    private String slo(UUID projectId, long sloId) {
        if (sloId < 1) {
            return "Select an SLO.";
        }
        return sloRules.find(sloId, projectId).isPresent() ? null : "SLO not found in this project.";
    }

    /** The SLO a rule watches, 0 for a rule of another type. */
    public static long sloTarget(String type, RawJson config) {
        record Target(long sloId) {}
        if (!type.startsWith("slo_")) {
            return 0;
        }
        try {
            return RawJson.decode(config, Target.class).sloId;
        } catch (JacksonException e) {
            return 0;
        }
    }
}
