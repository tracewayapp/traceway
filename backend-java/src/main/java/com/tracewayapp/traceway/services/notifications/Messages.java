package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.models.notifications.NotificationEmail;
import com.tracewayapp.traceway.models.notifications.NotificationEmail.EmailAlert;
import com.tracewayapp.traceway.models.notifications.NotificationEmail.EmailCheck;
import com.tracewayapp.traceway.models.notifications.NotificationEmail.EmailException;
import com.tracewayapp.traceway.models.notifications.NotificationEmail.EmailField;
import com.tracewayapp.traceway.models.notifications.NotificationEmail.EmailFlagged;
import com.tracewayapp.traceway.models.notifications.NotificationEmail.EmailTest;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.stereotype.Service;

import static com.tracewayapp.traceway.models.notifications.NotificationEmail.windowPhrase;
import static com.tracewayapp.traceway.models.notifications.NotificationMessage.CRITICAL;
import static com.tracewayapp.traceway.models.notifications.NotificationMessage.INFO;
import static com.tracewayapp.traceway.models.notifications.NotificationMessage.WARNING;
import static com.tracewayapp.traceway.util.Quoting.quote;
import static com.tracewayapp.traceway.util.TextFormat.fixed;

/** {@code notifications/messages.go}: the text, severity, link and email payload of every alert. */
@Service
public class Messages {
    private final Config config;

    Messages(Config config) {
        this.config = config;
    }

    /**
     * Makes a dashboard path absolute when APP_BASE_URL is set. Without it the path stays relative: a guessed localhost
     * origin would be wrong for everyone reading a Slack post, whereas the bare path still identifies the page.
     */
    public String dashboardUrl(String path) {
        String base = config.server().baseUrl();
        return base.isEmpty() || !path.startsWith("/") ? path : base + path;
    }

    static boolean isAbsoluteUrl(String u) {
        return u.startsWith("https://") || u.startsWith("http://");
    }

    private static String window(long minutes) {
        return windowPhrase(minutes);
    }

    /** One threshold alert: the headline is both the body and the email's first line. */
    static NotificationMessage alert(String subject, String headline, String severity, String url, String token,
                                             String project, String scopeLabel, String scope, String observed,
                                             String threshold, long windowMins) {
        return NotificationMessage.of(subject, headline, severity, url, NotificationEmail.of(
                new EmailAlert(project, headline, scopeLabel, scope, observed, threshold, windowMins))).withDedupToken(token);
    }

    /**
     * Opens the endpoints page on the window the rule evaluated, plus a minute for rows still being written. Rules
     * without a window of their own get the last 15 minutes.
     */
    static String endpointTimeRangeUrl(Instant now, long windowMinutes) {
        long window = windowMinutes <= 0 ? 15 : windowMinutes;
        return "/endpoints?from=" + now.minus(Minutes.of(window)).truncatedTo(ChronoUnit.SECONDS)
                + "&to=" + now.plusSeconds(60).truncatedTo(ChronoUnit.SECONDS);
    }

    static NotificationMessage errorRate(double rate, double threshold, long window, String project) {
        return alert("[" + project + "] Error rate " + fixed(rate, 1) + "% exceeds " + fixed(threshold, 1) + "%",
                "The error rate has reached " + fixed(rate, 1) + "% over the last " + window(window) + " (threshold: "
                        + fixed(threshold, 1) + "%).",
                rate >= threshold * 2 ? CRITICAL : WARNING, "/issues?preset=60m", "", project, "", "",
                fixed(rate, 1) + "% of requests", fixed(threshold, 1) + "%", window);
    }

    static NotificationMessage endpointLatency(String percentile, double latencyMs, double thresholdMs, String endpoint,
                                               long window, String project) {
        return alert("[" + project + "] " + percentile + " latency " + fixed(latencyMs, 0) + "ms on " + endpoint,
                "The " + percentile + " latency for " + endpoint + " has reached " + fixed(latencyMs, 0) + "ms over the last "
                        + window(window) + " (threshold: " + fixed(thresholdMs, 0) + "ms).",
                WARNING, endpointTimeRangeUrl(Instant.now(), window), endpoint, project, "Endpoint", endpoint,
                percentile + " " + fixed(latencyMs, 0) + "ms", fixed(thresholdMs, 0) + "ms", window);
    }

    static NotificationMessage apdexDrop(double apdex, double threshold, long total, long window, String project) {
        return alert("[" + project + "] Apdex dropped to " + fixed(apdex, 2) + " (threshold: " + fixed(threshold, 2) + ")",
                "The Apdex score has dropped to " + fixed(apdex, 2) + " across " + total + " requests over the last "
                        + window(window) + " (threshold: " + fixed(threshold, 2) + ").",
                apdex < 0.5 ? CRITICAL : WARNING, endpointTimeRangeUrl(Instant.now(), window), "", project, "", "",
                fixed(apdex, 2) + " across " + total + " requests", fixed(threshold, 2), window);
    }

    static NotificationMessage metricThreshold(String series, double value, String operator, double threshold,
                                               String aggregation, long window, String project) {
        String agg = aggregation.isEmpty() ? "avg" : aggregation;
        return alert("[" + project + "] Metric " + series + " is " + fixed(value, 2) + " (threshold: " + operator + " "
                        + fixed(threshold, 2) + ")",
                "The metric " + series + " has a " + agg + " of " + fixed(value, 2) + " over the last " + window(window)
                        + " which violates the threshold " + operator + " " + fixed(threshold, 2) + ".",
                Math.abs(value - threshold) > threshold * 0.2 ? CRITICAL : WARNING, "/dashboards?preset=60m", series,
                project, "Metric", series, agg + " " + fixed(value, 2), operator + " " + fixed(threshold, 2), window);
    }

    static NotificationMessage metricThresholdOverflow(String metric, int count, String operator, double threshold,
                                                       long window, String project) {
        return alert("[" + project + "] Metric " + metric + ": " + count + " more series breach the threshold (" + operator
                        + " " + fixed(threshold, 2) + ")",
                count + " more series of the metric " + metric + " violate the threshold " + operator + " "
                        + fixed(threshold, 2) + " over the last " + window(window)
                        + ". Group the metric on the metrics page to see them.",
                WARNING, "/dashboards?preset=60m", MetricSeries.overflowToken(metric), project, "Metric", metric,
                count + " more series", operator + " " + fixed(threshold, 2), window);
    }

    /** Rewords the series' alert, so the two share their scope and dedup token. */
    static NotificationMessage metricSeriesRecovered(String series, double value, String operator, double threshold,
                                                     String aggregation, long window, String project) {
        NotificationMessage m = metricThreshold(series, value, operator, threshold, aggregation, window, project);
        EmailAlert a = m.email().alert();
        String agg = aggregation.isEmpty() ? "avg" : aggregation;
        return alert("[" + project + "] Metric " + series + " recovered: " + fixed(value, 2) + " (threshold: " + operator
                        + " " + fixed(threshold, 2) + ")",
                "The metric " + series + " has a " + agg + " of " + fixed(value, 2) + " over the last " + window(window)
                        + " which no longer violates the threshold " + operator + " " + fixed(threshold, 2) + ".",
                INFO, m.url(), series, project, "Metric", series, a.observed(), a.threshold(), window).withRecovered();
    }

    static NotificationMessage metricSeriesSilenced(String series, String project) {
        return alert("[" + project + "] Metric " + series + " stopped reporting, alert closed",
                "The metric " + series + " has reported no data for over an hour while the metric's other series still"
                        + " report, so its alert is closed.",
                INFO, "/dashboards?preset=60m", series, project, "Metric", series, "", "", 0).withRecovered();
    }

    static NotificationMessage metricThresholdOverflowRecovered(String metric, String operator, double threshold,
                                                                long window, String project) {
        return alert("[" + project + "] Metric " + metric + " recovered: no series breaches the threshold (" + operator
                        + " " + fixed(threshold, 2) + ")",
                "No series of the metric " + metric + " violates the threshold " + operator + " " + fixed(threshold, 2)
                        + " over the last " + window(window) + ".",
                INFO, "/dashboards?preset=60m", MetricSeries.overflowToken(metric), project, "Metric", metric, "",
                operator + " " + fixed(threshold, 2), window).withRecovered();
    }

    static NotificationMessage noData(String dataType, long silenceMinutes, String project) {
        return alert("[" + project + "] No " + dataType + " data for " + silenceMinutes + " minutes",
                "No " + dataType + " data has been received for the last " + window(silenceMinutes) + ".",
                CRITICAL, "/", dataType, project, "Signal", dataType, "silent for " + silenceMinutes + " minutes", "", 0);
    }

    static NotificationMessage errorCount(long count, long threshold, long window, String project) {
        return alert("[" + project + "] " + count + " errors in last " + window(window),
                "There have been " + count + " errors in the last " + window(window) + " (threshold: " + threshold + ").",
                count >= threshold * 5 ? CRITICAL : WARNING, "/issues?preset=60m", "", project, "", "", count + " errors",
                threshold + " errors", window);
    }

    static NotificationMessage taskDuration(String task, double p95Ms, double thresholdMs, long window, String project) {
        return alert("[" + project + "] Task " + task + " P95 " + fixed(p95Ms, 0) + "ms exceeds " + fixed(thresholdMs, 0)
                        + "ms",
                "The task " + task + " P95 duration is " + fixed(p95Ms, 0) + "ms over the last " + window(window)
                        + " (threshold: " + fixed(thresholdMs, 0) + "ms).",
                WARNING, "/tasks?preset=60m", task, project, "Task", task, "P95 " + fixed(p95Ms, 0) + "ms",
                fixed(thresholdMs, 0) + "ms", window);
    }

    static NotificationMessage taskFailureRate(String task, double rate, double threshold, long failed, long total,
                                               long window, String project) {
        return alert("[" + project + "] Task " + task + " failure rate " + fixed(rate, 1) + "% exceeds "
                        + fixed(threshold, 1) + "%",
                "The task " + task + " failed " + failed + " of " + total + " executions (" + fixed(rate, 1)
                        + "%) over the last " + window(window) + " (threshold: " + fixed(threshold, 1) + "%).",
                rate >= threshold * 2 ? CRITICAL : WARNING, "/tasks?preset=60m", task, project, "Task", task,
                failed + " of " + total + " failed (" + fixed(rate, 1) + "%)", fixed(threshold, 1) + "%", window);
    }

    static NotificationMessage throughputDrop(double drop, long current, double expected, long window, String project) {
        return alert("[" + project + "] Throughput dropped " + fixed(drop, 0) + "% vs baseline",
                "Request throughput has dropped by " + fixed(drop, 0) + "%: " + current + " requests in the last "
                        + window(window) + " vs an expected " + fixed(expected, 0) + " based on the baseline window.",
                drop >= 80 ? CRITICAL : WARNING, endpointTimeRangeUrl(Instant.now(), window), "", project, "", "",
                current + " requests", fixed(expected, 0) + " expected", window);
    }

    static NotificationMessage endpointErrorRate(String endpoint, double rate, double threshold, String project) {
        return alert("[" + project + "] " + endpoint + " error rate " + fixed(rate, 1) + "%",
                "The endpoint " + endpoint + " has an error rate of " + fixed(rate, 1) + "% (threshold: "
                        + fixed(threshold, 1) + "%).",
                rate >= threshold * 2 ? CRITICAL : WARNING, endpointTimeRangeUrl(Instant.now(), 0), endpoint, project,
                "Endpoint", endpoint, fixed(rate, 1) + "% of requests", fixed(threshold, 1) + "%", 0);
    }

    /** @param level {@code critical}, {@code high} or {@code medium} */
    static NotificationMessage impactScore(String level, String endpoint, double score, String reason, String project) {
        String severity = switch (level) {
            case "critical" -> CRITICAL;
            case "high" -> WARNING;
            default -> INFO;
        };
        String became = level.equals("critical") ? "critical" : level + " impact";
        return alert("[" + project + "] Endpoint " + endpoint + " impact became " + level,
                "The endpoint " + endpoint + " has become " + became + " (impact score: " + fixed(score, 2) + "). Reason: "
                        + reason,
                severity, endpointTimeRangeUrl(Instant.now(), 0), endpoint, project, "Endpoint", endpoint,
                "impact score " + fixed(score, 2), reason, 0).withEndpoint(endpoint);
    }

    static String cost(double cost) {
        return "$" + fixed(cost, cost < 0.01 ? 4 : 2);
    }

    static NotificationMessage aiTraceCost(String trace, double cost, double threshold, String project) {
        return alert("[" + project + "] AI trace " + trace + " cost " + cost(cost) + " exceeds " + cost(threshold),
                "The AI trace " + quote(trace) + " cost " + cost(cost) + ", exceeding the threshold of " + cost(threshold)
                        + ".",
                cost >= threshold * 3 ? CRITICAL : WARNING, "/ai-traces?preset=60m", trace, project, "AI trace", trace,
                cost(cost), cost(threshold), 0);
    }

    static NotificationMessage aiConversationCost(String conversation, double cost, double threshold, String project) {
        return alert("[" + project + "] AI conversation cost " + cost(cost) + " exceeds " + cost(threshold),
                "The AI conversation " + quote(conversation) + " has cost " + cost(cost)
                        + " over the last 24 hours, exceeding the threshold of " + cost(threshold) + ".",
                cost >= threshold * 3 ? CRITICAL : WARNING, "/ai-traces/conversations?preset=24h", conversation, project,
                "Conversation", conversation, cost(cost) + " in 24 hours", cost(threshold), 0);
    }

    static NotificationMessage aiFlaggedContent(String conversation, String user, List<String> terms, String project) {
        String list = String.join(", ", terms);
        String body = conversation.isEmpty() ? "An AI conversation matched flagged terms: " + list + "."
                : "AI conversation " + quote(conversation) + " matched flagged terms: " + list + ".";
        if (!user.isEmpty()) {
            body += " User: " + user + ".";
        }
        return NotificationMessage.of("[" + project + "] AI conversation flagged: " + list, body, WARNING,
                "/ai-traces/conversations?preset=24h&flagged=1",
                NotificationEmail.of(new EmailFlagged(project, conversation, user, terms)));
    }

    /** What an exception alert says; {@code recordedAt} null leaves the time out. */
    record ExceptionDetails(String id, String hash, String errorType, String stackTrace, Map<String, String> attributes,
                            String appVersion, String serverName, Instant recordedAt, String traceType, String traceName) {
        /** What an alert says when the exception's row cannot be read. */
        static ExceptionDetails unknown(String hash) {
            return new ExceptionDetails("", hash, "Unknown Error", "", Map.of(), "", "", null, "", "");
        }
    }

    NotificationMessage newError(ExceptionDetails d, String project) {
        return exception("[" + project + "] New error: " + d.errorType, "A new error has been detected: " + d.errorType,
                "new_error", d, project);
    }

    NotificationMessage errorRegression(ExceptionDetails d, String project) {
        return exception("[" + project + "] Resolved error reappeared: " + d.errorType,
                "A previously resolved error has reappeared: " + d.errorType, "error_regression", d, project);
    }

    private NotificationMessage exception(String subject, String headline, String template, ExceptionDetails d,
                                                 String project) {
        String label = switch (d.traceType) {
            case "task" -> "Task";
            case "ai_trace" -> "AI trace";
            default -> "Endpoint";
        };
        List<EmailField> attributes = new ArrayList<>();
        Map<String, String> sorted = new TreeMap<>(d.attributes == null ? Map.of() : d.attributes);
        sorted.forEach((k, v) -> attributes.add(new EmailField(k, v)));
        String at = d.recordedAt == null ? "" : STAMP.format(d.recordedAt);
        NotificationEmail email = NotificationEmail.of(template, new EmailException(project, d.errorType, d.id, d.hash, at,
                d.appVersion, d.serverName, label, d.traceName, attributes, d.stackTrace));

        StringBuilder b = new StringBuilder(headline).append('\n');
        line(b, "Exception ID", d.id);
        line(b, "Hash", d.hash);
        line(b, "Occurred at", at);
        line(b, "App version", d.appVersion);
        line(b, "Server", d.serverName);
        line(b, label, d.traceName);
        if (!d.stackTrace.isEmpty()) {
            b.append("\n\nStack trace:\n").append(d.stackTrace);
        }
        if (!sorted.isEmpty()) {
            b.append("\n\nAttributes:");
            sorted.forEach((k, v) -> b.append("\n  ").append(k).append(": ").append(v));
        }
        if (!d.hash.isEmpty()) {
            b.append("\n\nView details: ").append(dashboardUrl("/issues/" + d.hash));
        }
        return NotificationMessage.of(subject, b.toString(), CRITICAL, "/issues/" + d.hash, email)
                .withEndpoint(d.traceType.equals("endpoint") ? d.traceName : "").withDedupToken(d.hash);
    }

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'")
            .withZone(ZoneOffset.UTC);

    private static void line(StringBuilder b, String label, String value) {
        if (!value.isEmpty()) {
            b.append('\n').append(label).append(": ").append(value);
        }
    }

    static NotificationMessage checkDown(CheckAlerts.Transition check, String project) {
        String body = "The synthetic check " + quote(check.checkName()) + " is failing (" + check.consecutiveFailures()
                + " consecutive failures).";
        if (!check.errorMsg().isEmpty()) {
            body += "\n\nLast error: " + check.errorMsg();
        }
        return NotificationMessage.of("[" + project + "] Check " + quote(check.checkName()) + " is down", body, CRITICAL,
                "/monitors/" + check.checkId(), NotificationEmail.of("check_down",
                        new EmailCheck(project, check.checkName(), check.consecutiveFailures(), check.errorMsg())))
                .withDedupToken("check:" + check.checkId());
    }

    static NotificationMessage checkRecovered(CheckAlerts.Transition check, String project) {
        return NotificationMessage.of("[" + project + "] Check " + quote(check.checkName()) + " recovered",
                "The synthetic check " + quote(check.checkName()) + " is passing again.", INFO,
                "/monitors/" + check.checkId(),
                NotificationEmail.of("check_recovered", new EmailCheck(project, check.checkName(), 0, "")))
                .withRecovered().withDedupToken("check:" + check.checkId());
    }

    public static NotificationMessage testChannel() {
        return test("Traceway Test Notification", "This is a test notification from Traceway. If you received this, your"
                + " notification channel is configured correctly.", "notification channel");
    }

    public static NotificationMessage testContactMethod() {
        return test("Traceway on-call test", "This is a test of your on-call contact method. If you received this, pages"
                + " will reach you here.", "on-call contact method");
    }

    private static NotificationMessage test(String subject, String body, String target) {
        return NotificationMessage.of(subject, body, INFO, "", NotificationEmail.of(new EmailTest(target)))
                .withRule("test", "Test");
    }

    static NotificationMessage sloBurnRate(SloAlertSource.Slo slo, double longBurn, double shortBurn, long longMinutes,
                                           long shortMinutes, double threshold, String project) {
        String longWindow = SloRules.windowLabel(longMinutes);
        String shortWindow = SloRules.windowLabel(shortMinutes);
        return alert("[" + project + "] SLO " + quote(slo.name()) + " burn rate " + fixed(longBurn, 1) + "x",
                "The SLO " + quote(slo.name()) + " is burning its error budget at " + fixed(longBurn, 1) + "x over the last "
                        + longWindow + " and " + fixed(shortBurn, 1) + "x over the last " + shortWindow + " (threshold "
                        + fixed(threshold, 1) + "x).",
                longBurn >= threshold * 2 ? CRITICAL : WARNING, "/slos/" + slo.id(), SloAlertSource.dedupToken(slo.id()),
                project, "SLO", slo.name(), fixed(longBurn, 1) + "x over " + longWindow + ", " + fixed(shortBurn, 1)
                        + "x over " + shortWindow, fixed(threshold, 1) + "x", longMinutes);
    }

    static NotificationMessage sloBudgetConsumed(SloAlertSource.Slo slo, double consumed, double threshold, String project) {
        String headline = "The SLO " + quote(slo.name()) + " has consumed " + fixed(consumed, 1) + "% of its "
                + slo.windowDays() + "-day error budget (threshold " + fixed(threshold, 0) + "%).";
        String subject = "[" + project + "] SLO " + quote(slo.name()) + " budget " + fixed(consumed, 0) + "% consumed";
        if (consumed >= 100) {
            headline = "The SLO " + quote(slo.name()) + " has exhausted its " + slo.windowDays() + "-day error budget: "
                    + fixed(consumed, 0) + "% consumed against a threshold of " + fixed(threshold, 0) + "%.";
            subject = "[" + project + "] SLO " + quote(slo.name()) + " error budget exhausted";
        }
        return alert(subject, headline, consumed >= 100 ? CRITICAL : WARNING, "/slos/" + slo.id(),
                SloAlertSource.dedupToken(slo.id()), project, "SLO", slo.name(), fixed(consumed, 1) + "% consumed",
                fixed(threshold, 0) + "%", slo.windowDays() * 1440);
    }

    static NotificationMessage sloRecovered(SloAlertSource.Slo slo, String detail, String project) {
        return alert("[" + project + "] SLO " + quote(slo.name()) + " recovered",
                "The SLO " + quote(slo.name()) + " recovered. " + detail, INFO, "/slos/" + slo.id(),
                SloAlertSource.dedupToken(slo.id()), project, "SLO", slo.name(), "", "", 0).withRecovered();
    }
}
