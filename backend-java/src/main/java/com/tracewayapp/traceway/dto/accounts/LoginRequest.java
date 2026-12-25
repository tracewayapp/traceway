package com.tracewayapp.traceway.dto.accounts;

/** @param scope empty for a session of the dashboard, or what the CLI may do */
public record LoginRequest(String email, String password, String scope) {}
