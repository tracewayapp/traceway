package com.tracewayapp.traceway.models.telemetry.search;

/** What narrows a grouped list: a substring of the name, root spans or not, and an HTTP method. Empty means all. */
public record NameFilter(String search, String root, String method) {
    public static final NameFilter NONE = new NameFilter("", "", "");
}
