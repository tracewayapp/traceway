package com.tracewayapp.traceway.query.promquery;

import com.tracewayapp.traceway.query.QueryError;
import com.tracewayapp.traceway.query.promql.engine.ExprPath;
import com.tracewayapp.traceway.query.promql.labels.Matcher;
import com.tracewayapp.traceway.query.promql.parser.Expr;
import com.tracewayapp.traceway.query.text.QueryDuration;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

/** The Grafana variables a dashboard query may use: the dashboard's interval and range. */
public final class DashboardVariables {
    /** OpenTelemetry SDKs export metrics every minute by default, which stands in for the scrape interval of Prometheus. */
    private static final long SCRAPE_INTERVAL = QueryDuration.MINUTE;

    /** The name runs to the end of the word, so {@code $__range_ms_test} is one unknown variable. */
    private static final Pattern REFERENCE = Pattern.compile("\\$(?:\\{(\\w+)}|(\\w+))");
    private static final Pattern LEFTOVER = Pattern.compile("\\$\\{?[A-Za-z_]\\w*|\\[\\[[A-Za-z_]\\w*");

    private DashboardVariables() {}

    /** Replaces the variables, as Grafana does before it sends a query, and leaves any other reference as written. */
    public static String expand(String query, Duration interval, Duration range) {
        long step = interval.toNanos();
        long span = range.toNanos();
        long rate = Math.max(step + SCRAPE_INTERVAL, 4 * SCRAPE_INTERVAL);
        return REFERENCE.matcher(query).replaceAll(match -> {
            String name = match.group(1) != null ? match.group(1) : match.group(2);
            String value = switch (name) {
                case "__rate_interval_ms" -> millis(rate);
                case "__rate_interval" -> duration(rate);
                case "__interval_ms" -> millis(step);
                case "__interval" -> duration(step);
                case "__range_ms" -> millis(span);
                case "__range_s" -> Long.toString(span / QueryDuration.SECOND);
                case "__range" -> duration(span);
                default -> match.group();
            };
            return java.util.regex.Matcher.quoteReplacement(value);
        });
    }

    private static String millis(long nanos) {
        return Long.toString(nanos / QueryDuration.MILLISECOND);
    }

    private static String duration(long nanos) {
        return QueryDuration.formatPrometheus(Math.max(nanos - nanos % QueryDuration.MILLISECOND, QueryDuration.MILLISECOND));
    }

    /** The first reference left in a text, null when there is none. */
    public static String leftover(String text) {
        java.util.regex.Matcher matcher = LEFTOVER.matcher(text);
        return matcher.find() ? matcher.group() : null;
    }

    public static QueryError unknown(String reference) {
        int from = 0;
        while (from < reference.length() && "${[".indexOf(reference.charAt(from)) >= 0) {
            from++;
        }
        return QueryError.badData("$" + reference.substring(from)
            + " is not a variable a dashboard has; use $__interval, $__rate_interval or $__range");
    }

    /**
     * Throws when a variable is left in the texts of a parsed query, the only places a $ can parse. In the replacement of
     * label_replace, {@code $1} and {@code ${name}} are the groups of its regular expression.
     */
    static void requireNone(Expr expr) {
        ExprPath.walk(expr, (node, path) -> {
            switch (node) {
                case Expr.VectorSelector selector -> {
                    for (Matcher matcher : selector.matchers) {
                        require(matcher.name() + " " + matcher.value());
                    }
                }
                case Expr.StringLiteral text when !isReplacement(text, path) -> require(text.value);
                default -> { }
            }
        });
    }

    private static boolean isReplacement(Expr text, List<Expr> path) {
        return !path.isEmpty() && path.getLast() instanceof Expr.Call call && call.function.name().equals("label_replace")
            && call.args.size() > 2 && call.args.get(2) == text;
    }

    private static void require(String text) {
        String reference = leftover(text);
        if (reference != null) {
            throw unknown(reference);
        }
    }
}
