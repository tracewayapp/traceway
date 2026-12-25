package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.models.accounts.OrganizationMember;
import java.time.Instant;
import java.util.List;

/** @param createdAt when the member joined */
public record OrganizationMemberResponse(int id, String email, String name, String role, Instant createdAt) {
    public static OrganizationMemberResponse of(OrganizationMember member) {
        return new OrganizationMemberResponse(member.id(), member.email(), member.name(), member.role(), member.createdAt());
    }

    public static List<OrganizationMemberResponse> listOf(List<OrganizationMember> members) {
        return members.stream().map(OrganizationMemberResponse::of).toList();
    }
}
