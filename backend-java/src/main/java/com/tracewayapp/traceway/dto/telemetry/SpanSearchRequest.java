package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.dto.PageRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

/** Searches every span of a project. */
public record SpanSearchRequest(@JsonUnwrapped SpanSelection selection, String orderBy, @NotNull @Valid PageRequest pagination) {}
