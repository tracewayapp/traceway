package com.tracewayapp.traceway.dto.accounts;

import jakarta.validation.constraints.Pattern;

public record MemberRoleRequest(@Pattern(regexp = "admin|user|readonly") String role) {}
