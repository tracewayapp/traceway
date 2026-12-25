package com.tracewayapp.traceway.services.dashboards;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.services.metrics.MetricQueryRules;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/** What a share link shows: the range and the tag filters signed into it. */
record EmbedView(Instant from, Instant to, @Nullable Map<String, String> tagFilters) {
    private static final Duration DEFAULT_WINDOW = Duration.ofHours(42);
    private static final Pattern TIMEFRAME = Pattern.compile("([0-9]+)([mhd])");
    /** PromQL reads it as the metric name, so the filter would pick a metric instead of restricting by a tag. */
    private static final String METRIC_NAME_LABEL = "__name__";

    private static final String RANGE_PROBLEM = "Send one timeframe or an explicit from and to range";

    /**
     * The view of a request; {@code from} and {@code to} are null for a relative one.
     *
     * @param timeframes the {@code timeframe} parameters of the URL
     */
    static EmbedView checked(@Nullable Instant from, @Nullable Instant to, @Nullable Map<String, String> tagFilters,
            List<String> timeframes) {
        Duration window = DEFAULT_WINDOW;
        if (!timeframes.isEmpty()) {
            if (timeframes.size() != 1 || from != null || to != null) {
                throw ApiException.invalid(RANGE_PROBLEM);
            }
            window = window(timeframes.getFirst());
        }
        if ((from == null) != (to == null)) {
            throw ApiException.invalid("Send both from and to, or neither for a relative timeframe");
        }
        Instant end = to == null ? Instant.now() : to;
        Instant start = from == null ? end.minus(window) : from;
        MetricQueryRules.requireRange(start, end);
        checkFilters(tagFilters);
        return new EmbedView(start, end, tagFilters);
    }

    private static Duration window(String timeframe) {
        Matcher m = TIMEFRAME.matcher(timeframe.startsWith("last") ? timeframe.substring(4) : timeframe);
        if (!m.matches()) {
            throw ApiException.invalid("timeframe must be a positive duration such as 30m, 42h or 7d");
        }
        Duration unit = switch (m.group(2)) {
            case "m" -> Duration.ofMinutes(1);
            case "h" -> Duration.ofHours(1);
            default -> Duration.ofDays(1);
        };
        long most = MetricQueryRules.MAX_RANGE.dividedBy(unit);
        String digits = m.group(1).replaceFirst("^0+", "");
        // No limit has more than seven digits; a longer count need not be parsed.
        if (digits.isEmpty() || digits.length() > 7 || Long.parseLong(digits) > most) {
            throw ApiException.invalid("timeframe must be positive and at most " + MetricQueryRules.MAX_RANGE.toDays() + " days");
        }
        return unit.multipliedBy(Long.parseLong(digits));
    }

    private static void checkFilters(@Nullable Map<String, String> tagFilters) {
        if (tagFilters == null) {
            return;
        }
        if (tagFilters.size() > MetricQueryRules.MAX_TAG_FILTERS) {
            throw ApiException.invalid("a maximum of " + MetricQueryRules.MAX_TAG_FILTERS + " tag filters can be applied");
        }
        tagFilters.forEach((key, value) -> {
            // An empty value is an account the host failed to resolve, and it would match every row without the tag.
            if (key.isEmpty() || value.isEmpty()) {
                throw ApiException.invalid("tag filters need a non-empty tag and value");
            }
            if (key.equals(METRIC_NAME_LABEL)) {
                throw ApiException.invalid(METRIC_NAME_LABEL + " cannot be a tag filter");
            }
        });
    }

    /** The same length of time, ending now. */
    EmbedView rolledForward() {
        Instant now = Instant.now();
        return new EmbedView(now.minus(Duration.between(from, to)), now, tagFilters);
    }
}
