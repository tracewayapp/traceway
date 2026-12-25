package com.tracewayapp.traceway.models.telemetry.search;

/** {@code type} is issues, messages or anything else for both. */
public record IssueSearch(String text, String type, boolean includeArchived) {}
