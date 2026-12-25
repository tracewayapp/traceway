package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.models.oncall.Shift;
import java.time.Instant;
import java.util.List;

/** One stretch of one person being on call; an override has no layer. */
public record ShiftResponse(int userId, String layerId, Instant start, Instant end, boolean isOverride) {
    public static List<ShiftResponse> of(List<Shift> shifts) {
        return shifts.stream()
                .map(shift -> new ShiftResponse(shift.userId(), shift.layerId(), shift.start(), shift.end(), shift.isOverride()))
                .toList();
    }
}
