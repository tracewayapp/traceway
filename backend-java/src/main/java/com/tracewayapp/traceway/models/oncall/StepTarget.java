package com.tracewayapp.traceway.models.oncall;

import java.util.Objects;

/** Whom a step of an escalation policy notifies: a type and the id of one of that type. */
public record StepTarget(String type, int id) {
    /** Whoever is on call on it. */
    public static final String SCHEDULE = "schedule";
    /** Every member. */
    public static final String TEAM = "team";
    public static final String USER = "user";
    /** A notification channel, which reaches nobody in particular. */
    public static final String CHANNEL = "channel";

    public StepTarget {
        type = Objects.requireNonNullElse(type, "");
    }
}
