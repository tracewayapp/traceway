package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.models.telemetry.search.AttributeFilter;
import jakarta.validation.Valid;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** The requests one endpoint answered. */
public record EndpointRequestsRequest(@Valid @JsonUnwrapped ListRequest list, @Nullable List<AttributeFilter> attributeFilters) {}
