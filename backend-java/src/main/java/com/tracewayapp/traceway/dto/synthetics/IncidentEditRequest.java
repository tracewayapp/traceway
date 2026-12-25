package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.json.KeepNull;
import com.tracewayapp.traceway.util.Strings;
import org.hibernate.validator.constraints.CodePointLength;

/** What an incident becomes. An empty {@code resolvedAt} reopens it; an absent one leaves it alone. */
public record IncidentEditRequest(
        @CodePointLength(max = 200, message = "Title must be 200 characters or fewer.")
        String title,
        @KeepNull String startedAt,
        @KeepNull String resolvedAt) {
    public IncidentEditRequest {
        title = Strings.trimSpace(title);
    }

    public boolean changesTimes() {
        return startedAt != null || resolvedAt != null;
    }
}
