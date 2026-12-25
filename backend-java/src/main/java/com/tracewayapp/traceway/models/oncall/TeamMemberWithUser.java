package com.tracewayapp.traceway.models.oncall;

public record TeamMemberWithUser(int teamId, int userId, int position, String name, String email) {}
