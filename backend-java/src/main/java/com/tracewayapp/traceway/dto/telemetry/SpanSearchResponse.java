package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.dto.PageResponse.PageInfo;
import com.tracewayapp.traceway.models.telemetry.Span;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** @param services what the range can be filtered by; empty when that could not be read */
public record SpanSearchResponse(@Nullable List<Span> data, PageInfo pagination, List<String> services) {}
