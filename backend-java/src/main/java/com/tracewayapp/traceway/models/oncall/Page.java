package com.tracewayapp.traceway.models.oncall;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.RuleType;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** A call for help that goes from person to person until somebody acknowledges it. */
public record Page(int id, int organizationId, UUID projectId, @Nullable Integer policyId, RawJson policySnapshot,
        @Nullable Integer ruleId, String ruleName, String ruleType, String subject, String body, String url, String severity,
        String urgency, String status, String dedupKey, int eventCount, Instant lastEventAt, int escalationLevel,
        int repeatIteration, @Nullable Instant nextEscalationAt, @Nullable Instant lastEscalatedAt,
        @Nullable Integer acknowledgedBy, String acknowledgedVia, @Nullable Instant acknowledgedAt,
        @Nullable Integer resolvedBy, @Nullable Instant resolvedAt, Instant createdAt, Instant updatedAt) {
    public static final String OPEN = "open";
    public static final String ACKNOWLEDGED = "acknowledged";
    public static final String RESOLVED = "resolved";

    /** Not a status of a page, but what a list calls the open and the acknowledged ones together. */
    public static final String ACTIVE = "active";

    private static final int MAX_KEY_BYTES = 300;

    /**
     * What tells the alerts of a rule apart, shared by escalation pages and the firing rows that close them. PostgreSQL
     * allows 300 characters; the limit is in bytes so pages opened before still match.
     */
    public static String dedupKey(int ruleId, String token) {
        String prefix = ruleId + "|";
        byte[] bytes = token.getBytes(StandardCharsets.UTF_8);
        if (prefix.length() + bytes.length <= MAX_KEY_BYTES) {
            return prefix + token;
        }
        try {
            byte[] sum = MessageDigest.getInstance("SHA-256").digest(bytes);
            return prefix + HexFormat.of().formatHex(Arrays.copyOf(sum, 16));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The exception hash the page was opened for, or {@code ""} when it is not linked to an issue. */
    public String issueHash() {
        if (!ruleType.equals(RuleType.NEW_ERROR) && !ruleType.equals(RuleType.ERROR_REGRESSION)) {
            return "";
        }
        int bar = dedupKey.indexOf('|');
        return bar < 0 ? "" : dedupKey.substring(bar + 1);
    }

    public Page withId(int v) {
        return new Page(v, organizationId, projectId, policyId, policySnapshot, ruleId, ruleName, ruleType, subject, body,
                url, severity, urgency, status, dedupKey, eventCount, lastEventAt, escalationLevel, repeatIteration,
                nextEscalationAt, lastEscalatedAt, acknowledgedBy, acknowledgedVia, acknowledgedAt, resolvedBy,
                resolvedAt, createdAt, updatedAt);
    }
}
