package com.tracewayapp.traceway.models.accounts;

import java.time.Instant;

public record Organization(int id, String name, String timezone, Instant createdAt) {}
