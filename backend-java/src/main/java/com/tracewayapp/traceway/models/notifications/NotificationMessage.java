package com.tracewayapp.traceway.models.notifications;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.json.OmitEmpty;

/**
 * What a channel or contact method delivers. Stored in {@code notification_outbox.message}, where another version may read
 * it: add fields, never rename them.
 *
 * @param recovered  the notice that closes an alert (severity cannot carry it: info is shared with test messages)
 * @param dedupToken the stable identity of what fired within the rule (exception hash, endpoint, metric series; empty
 *                   for rule-level conditions). Page dedup keys are built from it, never from the URL. Not persisted.
 */
public record NotificationMessage(
        @JsonProperty("Subject") String subject,
        @JsonProperty("Body") String body,
        @JsonProperty("HTMLBody") String htmlBody,
        @JsonProperty("Severity") String severity,
        @JsonProperty("RuleType") String ruleType,
        @JsonProperty("RuleName") String ruleName,
        @JsonProperty("URL") String url,
        @JsonProperty("Endpoint") String endpoint,
        @JsonProperty("Email") @OmitEmpty NotificationEmail email,
        @JsonProperty("Recovered") @OmitEmpty boolean recovered,
        @JsonIgnore String dedupToken) {
    public static final String INFO = "info";
    public static final String WARNING = "warning";
    public static final String CRITICAL = "critical";

    public NotificationMessage {
        subject = nz(subject);
        body = nz(body);
        htmlBody = nz(htmlBody);
        severity = nz(severity);
        ruleType = nz(ruleType);
        ruleName = nz(ruleName);
        url = nz(url);
        endpoint = nz(endpoint);
        dedupToken = nz(dedupToken);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    public static NotificationMessage of(String subject, String body, String severity, String url, NotificationEmail email) {
        return new NotificationMessage(subject, body, "", severity, "", "", url, "", email, false, "");
    }

    public NotificationMessage withRule(String type, String name) {
        return new NotificationMessage(subject, body, htmlBody, severity, type, name,
                url, endpoint, email, recovered, dedupToken);
    }

    public NotificationMessage withSeverity(String v) {
        return new NotificationMessage(subject, body, htmlBody, v, ruleType, ruleName,
                url, endpoint, email, recovered, dedupToken);
    }

    public NotificationMessage withBody(String v) {
        return new NotificationMessage(subject, v, htmlBody, severity, ruleType, ruleName,
                url, endpoint, email, recovered, dedupToken);
    }

    public NotificationMessage withUrl(String v) {
        return new NotificationMessage(subject, body, htmlBody, severity, ruleType, ruleName,
                v, endpoint, email, recovered, dedupToken);
    }

    public NotificationMessage withEndpoint(String v) {
        return new NotificationMessage(subject, body, htmlBody, severity, ruleType, ruleName,
                url, v, email, recovered, dedupToken);
    }

    public NotificationMessage withRecovered() {
        return new NotificationMessage(subject, body, htmlBody, severity, ruleType, ruleName,
                url, endpoint, email, true, dedupToken);
    }

    public NotificationMessage withDedupToken(String v) {
        return new NotificationMessage(subject, body, htmlBody, severity, ruleType, ruleName,
                url, endpoint, email, recovered, v);
    }

    /** The exception hash of an error alert, or {@code ""}. */
    public String issueHash() {
        return email == null || email.exception() == null ? "" : email.exception().hash();
    }
}
