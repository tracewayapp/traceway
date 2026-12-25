package com.tracewayapp.traceway.models.oncall;

import java.util.List;
import java.util.Objects;

public record Layer(String id, String name, String rotationType, String handoffTime, int handoffDay, int intervalDays,
                    String rotationStart, List<Integer> userIds, List<Restriction> restrictions) {
    public Layer {
        id = Objects.requireNonNullElse(id, "");
        name = Objects.requireNonNullElse(name, "");
        rotationType = Objects.requireNonNullElse(rotationType, "");
        handoffTime = Objects.requireNonNullElse(handoffTime, "");
        rotationStart = Objects.requireNonNullElse(rotationStart, "");
    }

    public Layer withId(String v) {
        return new Layer(v, name, rotationType, handoffTime, handoffDay, intervalDays, rotationStart, userIds, restrictions);
    }

    public Layer withUserIds(List<Integer> v) {
        return new Layer(id, name, rotationType, handoffTime, handoffDay, intervalDays, rotationStart, v, restrictions);
    }
}
