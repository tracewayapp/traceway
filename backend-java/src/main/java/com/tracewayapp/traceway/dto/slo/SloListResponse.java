package com.tracewayapp.traceway.dto.slo;

import com.tracewayapp.traceway.models.slo.Slo;
import java.util.List;

/** The objectives of a project by name. */
public record SloListResponse(List<SloResponse> slos) {
    public static SloListResponse of(List<Slo> slos) {
        return new SloListResponse(slos.stream().map(SloResponse::of).toList());
    }
}
