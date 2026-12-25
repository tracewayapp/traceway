package com.tracewayapp.traceway.dto.overview;

import com.tracewayapp.traceway.dto.PageRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** Which on-call pages of an organization to list; an empty {@code status} is those that are not resolved. */
public record OverviewPagesRequest(String status, String search, @Nullable Instant fromDate, @Nullable Instant toDate,
        @NotNull @Valid PageRequest pagination) {}
