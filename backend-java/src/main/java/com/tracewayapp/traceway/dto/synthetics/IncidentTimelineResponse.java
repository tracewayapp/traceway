package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.models.synthetics.CheckIncident;
import com.tracewayapp.traceway.models.synthetics.IncidentUpdate;
import java.util.List;

/** An incident and its timeline, newest first. */
public record IncidentTimelineResponse(IncidentResponse incident, List<IncidentUpdateResponse> updates) {
    public static IncidentTimelineResponse of(CheckIncident incident, List<IncidentUpdate> updates) {
        return new IncidentTimelineResponse(IncidentResponse.of(incident),
                updates.stream().map(IncidentUpdateResponse::of).toList());
    }
}
