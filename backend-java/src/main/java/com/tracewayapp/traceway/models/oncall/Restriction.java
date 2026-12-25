package com.tracewayapp.traceway.models.oncall;

import java.util.Objects;

public record Restriction(String type, String startTime, String endTime, int startDay, int endDay) {
    public Restriction {
        type = Objects.requireNonNullElse(type, "");
        startTime = Objects.requireNonNullElse(startTime, "");
        endTime = Objects.requireNonNullElse(endTime, "");
    }
}
