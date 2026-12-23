package com.tracewayapp.traceway.oncall;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.json.RawJson;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/** {@code models/oncall.model.go} and {@code models/escalation.model.go}. */
public final class OncallModels {
    private OncallModels() {}

    public static final String OPEN = "open";
    public static final String ACKNOWLEDGED = "acknowledged";
    public static final String RESOLVED = "resolved";
    public static final String HIGH = "high";
    public static final String LOW = "low";

    public record Team(int id, int organizationId, String name, String description, Instant createdAt, Instant updatedAt) {}

    public record TeamWithCounts(int id, int organizationId, String name, String description, Instant createdAt,
                                 Instant updatedAt, int memberCount, int projectCount, int scheduleCount) {}

    public record TeamMember(int id, int teamId, int userId, int position, Instant createdAt) {}

    public record TeamMemberWithUser(int teamId, int userId, int position, String name, String email) {}

    public record ProjectTeam(int id, UUID projectId, int teamId, Instant createdAt) {}

    public record TeamProjectRow(int teamId, UUID projectId, String name) {}

    public record OncallSchedule(int id, int organizationId, int teamId, String name, String description, String timezone,
                                 RawJson definition, Integer createdBy, Instant createdAt, Instant updatedAt) {
        OncallSchedule withDefinition(RawJson v, Instant at) {
            return new OncallSchedule(id, organizationId, teamId, name, description, timezone, v, createdBy, createdAt, at);
        }
    }

    public record OncallOverride(int id, int scheduleId, int userId, Instant startAt, Instant endAt, Integer createdBy,
                                 Instant createdAt) {}

    /** The JSON of {@code oncall_schedules.definition}. */
    public record ScheduleDefinition(int schemaVersion, List<Layer> layers) {}

    public record Layer(String id, String name, String rotationType, String handoffTime, int handoffDay, int intervalDays,
                        String rotationStart, List<Integer> userIds, List<Restriction> restrictions) {
        public Layer {
            id = nz(id);
            name = nz(name);
            rotationType = nz(rotationType);
            handoffTime = nz(handoffTime);
            rotationStart = nz(rotationStart);
        }

        Layer withId(String v) {
            return new Layer(v, name, rotationType, handoffTime, handoffDay, intervalDays, rotationStart, userIds, restrictions);
        }

        Layer withUserIds(List<Integer> v) {
            return new Layer(id, name, rotationType, handoffTime, handoffDay, intervalDays, rotationStart, v, restrictions);
        }
    }

    public record Restriction(String type, String startTime, String endTime, int startDay, int endDay) {
        public Restriction {
            type = nz(type);
            startTime = nz(startTime);
            endTime = nz(endTime);
        }
    }

    static <T> List<T> nz(List<T> list) {
        return list == null ? List.of() : list;
    }

    static String nz(String s) {
        return s == null ? "" : s;
    }

    public record EscalationPolicy(int id, int organizationId, String name, RawJson definition, Integer createdBy,
                                   Instant createdAt, Instant updatedAt) {}

    /** The JSON of {@code escalation_policies.definition} and of a page's snapshot. */
    public record PolicyDefinition(int schemaVersion, List<PolicyStep> steps, int repeatCount, @OmitEmpty String urgency) {
        public PolicyDefinition {
            urgency = nz(urgency);
        }
    }

    public record PolicyStep(List<StepTarget> targets, int delayMinutes) {}

    public record StepTarget(String type, int id) {
        public StepTarget {
            type = nz(type);
        }
    }

    public record Page(int id, int organizationId, UUID projectId, Integer policyId, RawJson policySnapshot, Integer ruleId,
                       String ruleName, String ruleType, String subject, String body, String url, String severity,
                       String urgency, String status, @JsonIgnore String dedupKey, int eventCount, Instant lastEventAt,
                       int escalationLevel, int repeatIteration, Instant nextEscalationAt, Instant lastEscalatedAt,
                       Integer acknowledgedBy, String acknowledgedVia, Instant acknowledgedAt, Integer resolvedBy,
                       Instant resolvedAt, Instant createdAt, Instant updatedAt) {
        /** The exception hash the page was opened for, or {@code ""} when it is not linked to an issue. */
        String issueHash() {
            if (!ruleType.equals("new_error") && !ruleType.equals("error_regression")) {
                return "";
            }
            int bar = dedupKey.indexOf('|');
            return bar < 0 ? "" : dedupKey.substring(bar + 1);
        }

        Page withId(int v) {
            return new Page(v, organizationId, projectId, policyId, policySnapshot, ruleId, ruleName, ruleType, subject, body,
                    url, severity, urgency, status, dedupKey, eventCount, lastEventAt, escalationLevel, repeatIteration,
                    nextEscalationAt, lastEscalatedAt, acknowledgedBy, acknowledgedVia, acknowledgedAt, resolvedBy,
                    resolvedAt, createdAt, updatedAt);
        }
    }

    public record UserContactMethod(int id, int userId, String methodType, RawJson config, boolean enabled,
                                    boolean verified, @JsonIgnore String verificationCodeHash,
                                    @JsonIgnore Instant verificationExpiresAt, @JsonIgnore int verificationAttempts,
                                    Instant createdAt) {
        UserContactMethod withId(int v) {
            return new UserContactMethod(v, userId, methodType, config, enabled, verified, verificationCodeHash,
                    verificationExpiresAt, verificationAttempts, createdAt);
        }
    }

    public record UserNotificationRule(int id, int userId, String urgency, int position, int delayMinutes,
                                       int contactMethodId, Instant createdAt) {}

    public record PageNotification(int id, int pageId, int level, int iteration, Integer userId, String targetDesc,
                                   String methodType, String status, String errorMsg, Instant scheduledFor,
                                   @JsonIgnore String ackTokenHash, Instant createdAt, Instant sentAt) {}

    /**
     * {@code models.RulePageDedupKey}, shared by escalation pages and the firing rows that close them. PostgreSQL allows
     * 300 characters; the limit is in bytes so pages opened before still match.
     */
    public static String rulePageDedupKey(int ruleId, String token) {
        String prefix = ruleId + "|";
        byte[] bytes = token.getBytes(StandardCharsets.UTF_8);
        if (prefix.length() + bytes.length <= 300) {
            return prefix + token;
        }
        try {
            byte[] sum = MessageDigest.getInstance("SHA-256").digest(bytes);
            return prefix + HexFormat.of().formatHex(Arrays.copyOf(sum, 16));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
