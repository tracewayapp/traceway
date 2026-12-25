package com.tracewayapp.traceway.models.oncall;

import java.util.UUID;

public record TeamProjectRow(int teamId, UUID projectId, String name) {}
