package com.tracewayapp.traceway.dto.overview;

import com.tracewayapp.traceway.dto.PageRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** Which incidents of an organization to list: those going on at some time in the range. */
public record OverviewIncidentsRequest(String search, @Nullable Instant fromDate, @Nullable Instant toDate,
        @NotNull @Valid PageRequest pagination) {}
