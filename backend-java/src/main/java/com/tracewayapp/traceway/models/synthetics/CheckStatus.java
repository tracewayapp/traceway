package com.tracewayapp.traceway.models.synthetics;

/** The state of a monitor and the outcome of one run ({@code missed} runs never executed). */
public final class CheckStatus {
    private CheckStatus() {}

    public static final String UP = "up";
    public static final String DOWN = "down";
    public static final String UNKNOWN = "unknown";
    public static final String MISSED = "missed";
}
