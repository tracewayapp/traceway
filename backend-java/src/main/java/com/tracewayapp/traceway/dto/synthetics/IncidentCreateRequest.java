package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.util.Strings;
import jakarta.validation.constraints.NotEmpty;
import org.hibernate.validator.constraints.CodePointLength;

/**
 * An outage no monitor has noticed, recorded on a status page. It starts now and is still going on unless the times, which
 * are RFC 3339, say otherwise.
 */
public record IncidentCreateRequest(
        @NotEmpty(message = "Title is required.")
        @CodePointLength(max = 200, message = "Title must be 200 characters or fewer.")
        String title,
        String startedAt,
        String resolvedAt,
        @CodePointLength(max = 2000, message = "Message must be 2000 characters or fewer.")
        String message) {
    public IncidentCreateRequest {
        title = Strings.trimSpace(title);
        message = Strings.trimSpace(message);
    }
}
