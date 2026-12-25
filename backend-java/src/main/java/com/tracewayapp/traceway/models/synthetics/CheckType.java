package com.tracewayapp.traceway.models.synthetics;

import java.util.Set;

/** The kinds of monitor. */
public final class CheckType {
    private CheckType() {}

    public static final String HTTP = "http";
    public static final String TCP = "tcp";
    public static final String BROWSER = "browser";

    public static final Set<String> ALL = Set.of(HTTP, TCP, BROWSER);
}
