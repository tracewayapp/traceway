package com.tracewayapp.traceway.models.telemetry.search;

import java.util.Collection;

/** The column and direction a list was asked to be sorted by. */
public record SortOrder(String by, String direction) {
    public boolean ascending() {
        return "asc".equals(direction);
    }

    /** The requested column when it may be sorted by, else the fallback. */
    public String column(Collection<String> allowed, String fallback) {
        return allowed.contains(by) ? by : fallback;
    }

    public String keyword() {
        return ascending() ? "ASC" : "DESC";
    }
}
