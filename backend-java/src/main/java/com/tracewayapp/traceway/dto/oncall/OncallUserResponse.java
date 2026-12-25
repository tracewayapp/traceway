package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.models.accounts.OrganizationMember;

/** Somebody who is on call, or will be. */
public record OncallUserResponse(int userId, String name, String email) {
    public static OncallUserResponse of(OrganizationMember member) {
        return new OncallUserResponse(member.id(), member.name(), member.email());
    }
}
