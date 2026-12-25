package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.dto.PageRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

/**
 * Which on-call pages of a project to list.
 *
 * @param status {@code open}, {@code acknowledged}, {@code resolved}, {@code active} for the first two, or {@code ""} for all
 */
public record PageListRequest(String status, @NotNull @Valid PageRequest pagination) {}
