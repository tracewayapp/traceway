package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.dto.PageResponse.PageInfo;
import com.tracewayapp.traceway.models.telemetry.Span;
import java.util.List;

/** @param services what the range can be filtered by; empty when that could not be read */
public record SpanSearchResponse(List<Span> data, PageInfo pagination, List<String> services) {}
