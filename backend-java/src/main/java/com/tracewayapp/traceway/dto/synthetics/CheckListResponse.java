package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import java.util.List;

/** The monitors of a project. */
public record CheckListResponse(List<CheckResponse> checks) {
    public static CheckListResponse of(List<SyntheticCheck> checks) {
        return new CheckListResponse(checks.stream().map(CheckResponse::of).toList());
    }
}
