package com.tracewayapp.traceway.alerting;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.json.OmitEmpty;
import java.util.List;

/** {@code models.NotificationEmail}: a template name plus one typed payload. Stored in the outbox, so a wire format. */
public record NotificationEmail(
        @JsonProperty("Template") String template,
        @JsonProperty("Exception") @OmitEmpty EmailException exception,
        @JsonProperty("Check") @OmitEmpty EmailCheck check,
        @JsonProperty("Alert") @OmitEmpty EmailAlert alert,
        @JsonProperty("Flagged") @OmitEmpty EmailFlagged flagged,
        @JsonProperty("Page") @OmitEmpty EmailPage page,
        @JsonProperty("Test") @OmitEmpty EmailTest test) {

    public static NotificationEmail of(String template, EmailException v) {
        return new NotificationEmail(template, v, null, null, null, null, null);
    }

    public static NotificationEmail of(String template, EmailCheck v) {
        return new NotificationEmail(template, null, v, null, null, null, null);
    }

    public static NotificationEmail of(EmailAlert v) {
        return new NotificationEmail("alert", null, null, v, null, null, null);
    }

    public static NotificationEmail of(EmailFlagged v) {
        return new NotificationEmail("ai_flagged", null, null, null, v, null, null);
    }

    public static NotificationEmail of(EmailPage v) {
        return new NotificationEmail("page", null, null, null, null, v, null);
    }

    public static NotificationEmail of(EmailTest v) {
        return new NotificationEmail("test", null, null, null, null, null, v);
    }

    public record EmailField(@JsonProperty("Label") String label, @JsonProperty("Value") String value) {}

    public record EmailException(
            @JsonProperty("ProjectName") String projectName,
            @JsonProperty("ErrorType") String errorType,
            @JsonProperty("ExceptionId") String exceptionId,
            @JsonProperty("Hash") String hash,
            @JsonProperty("OccurredAt") String occurredAt,
            @JsonProperty("AppVersion") String appVersion,
            @JsonProperty("ServerName") String serverName,
            @JsonProperty("TraceLabel") String traceLabel,
            @JsonProperty("TraceName") String traceName,
            @JsonProperty("Attributes") @OmitEmpty List<EmailField> attributes,
            @JsonProperty("StackTrace") String stackTrace) {}

    public record EmailCheck(
            @JsonProperty("ProjectName") String projectName,
            @JsonProperty("CheckName") String checkName,
            @JsonProperty("ConsecutiveFailures") int consecutiveFailures,
            @JsonProperty("LastError") String lastError) {}

    public record EmailAlert(
            @JsonProperty("ProjectName") String projectName,
            @JsonProperty("Headline") String headline,
            @JsonProperty("ScopeLabel") String scopeLabel,
            @JsonProperty("Scope") String scope,
            @JsonProperty("Observed") String observed,
            @JsonProperty("Threshold") String threshold,
            @JsonProperty("WindowMins") long windowMins) {
        /** {@code WindowMins} as the alert email shows it; the template calls it as {@code .Window}. */
        public String window() {
            return windowPhrase(windowMins);
        }
    }

    public record EmailFlagged(
            @JsonProperty("ProjectName") String projectName,
            @JsonProperty("ConversationId") String conversationId,
            @JsonProperty("UserId") String userId,
            @JsonProperty("Terms") List<String> terms) {}

    public record EmailPage(
            @JsonProperty("BodyText") String bodyText,
            @JsonProperty("RuleName") String ruleName,
            @JsonProperty("EventCount") int eventCount,
            @JsonProperty("EscalationLevel") int escalationLevel) {}

    public record EmailTest(@JsonProperty("Target") String target) {}

    /** {@code models.WindowPhrase}: a rule's window in a sentence: "5 minutes", "24 hours", "30 days". */
    public static String windowPhrase(long minutes) {
        String unit = "minute";
        long n = minutes;
        if (minutes >= 2880 && minutes % 1440 == 0) {
            unit = "day";
            n = minutes / 1440;
        } else if (minutes >= 60 && minutes % 60 == 0) {
            unit = "hour";
            n = minutes / 60;
        }
        return n == 1 ? unit : n + " " + unit + "s";
    }
}
