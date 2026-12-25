package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.models.synthetics.IncidentUpdate;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.validation.OneOf;
import org.hibernate.validator.constraints.CodePointLength;

/** An entry for the public timeline of an incident. */
public record IncidentUpdateRequest(
        @OneOf(value = {IncidentUpdate.INVESTIGATING, IncidentUpdate.IDENTIFIED, IncidentUpdate.MONITORING, IncidentUpdate.NOTE,
                IncidentUpdate.RESOLVED},
                message = "Status must be one of investigating, identified, monitoring, update, resolved.")
        String status,
        @CodePointLength(max = 2000, message = "Message must be 2000 characters or fewer.")
        String message) {
    public IncidentUpdateRequest {
        message = Strings.trimSpace(message);
    }
}
