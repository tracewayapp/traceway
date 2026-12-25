package com.tracewayapp.traceway.dto.overview;

import com.tracewayapp.traceway.dto.PageRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;

/** Which issues of an organization to list, and in what order. */
public record OverviewIssuesRequest(Instant fromDate, Instant toDate, String orderBy, @NotNull @Valid PageRequest pagination,
        String search, String searchType) {
    private static final Instant ZERO_TIME = Instant.parse("0001-01-01T00:00:00Z");

    public OverviewIssuesRequest {
        fromDate = fromDate == null ? ZERO_TIME : fromDate;
        toDate = toDate == null ? ZERO_TIME : toDate;
    }
}
