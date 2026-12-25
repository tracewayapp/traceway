package com.tracewayapp.traceway.dto.accounts;

import jakarta.validation.constraints.Pattern;

/** @param role {@code default} for the role the member has in the organization */
public record ProjectRoleRequest(@Pattern(regexp = "default|user|readonly") String role) {}
