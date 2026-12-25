package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.dto.PageRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

/** Which runs of a monitor to list; an empty {@code status} is every outcome. */
public record CheckResultsRequest(String fromDate, String toDate, String status, @NotNull @Valid PageRequest pagination) {}
