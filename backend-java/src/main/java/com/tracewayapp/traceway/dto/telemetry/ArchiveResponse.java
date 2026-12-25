package com.tracewayapp.traceway.dto.telemetry;

/** How many issues were archived, and how many on-call pages that resolved. */
public record ArchiveResponse(int archived, int resolvedPages) {}
