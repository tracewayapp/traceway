package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.accounts.OrganizationMember;
import com.tracewayapp.traceway.models.oncall.Page;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * An on-call page, with the names of who handled it.
 *
 * @param issueHash the issue it was opened for, {@code ""} when it is about something else
 */
public record OncallPageResponse(int id, int organizationId, UUID projectId, @Nullable Integer policyId, RawJson policySnapshot,
        @Nullable Integer ruleId, String ruleName, String ruleType, String subject, String body, String url, String severity,
        String urgency, String status, int eventCount, Instant lastEventAt, int escalationLevel, int repeatIteration,
        @Nullable Instant nextEscalationAt, @Nullable Instant lastEscalatedAt, @Nullable Integer acknowledgedBy,
        String acknowledgedVia, @Nullable Instant acknowledgedAt, @Nullable Integer resolvedBy, @Nullable Instant resolvedAt,
        Instant createdAt, Instant updatedAt, String issueHash, @OmitEmpty String acknowledgedByName,
        @OmitEmpty String resolvedByName) {

    public static OncallPageResponse of(Page page, Map<Integer, OrganizationMember> members) {
        return new OncallPageResponse(page.id(), page.organizationId(), page.projectId(), page.policyId(), page.policySnapshot(),
                page.ruleId(), page.ruleName(), page.ruleType(), page.subject(), page.body(), page.url(), page.severity(),
                page.urgency(), page.status(), page.eventCount(), page.lastEventAt(), page.escalationLevel(),
                page.repeatIteration(), page.nextEscalationAt(), page.lastEscalatedAt(), page.acknowledgedBy(),
                page.acknowledgedVia(), page.acknowledgedAt(), page.resolvedBy(), page.resolvedAt(), page.createdAt(),
                page.updatedAt(), page.issueHash(), name(members, page.acknowledgedBy()), name(members, page.resolvedBy()));
    }

    private static String name(Map<Integer, OrganizationMember> members, @Nullable Integer userId) {
        OrganizationMember member = userId == null ? null : members.get(userId);
        return member == null ? "" : member.name();
    }
}
