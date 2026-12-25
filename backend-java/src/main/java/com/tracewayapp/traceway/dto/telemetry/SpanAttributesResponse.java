package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.json.OmitEmpty;
import java.util.Map;

/** @param attributesOmitted there are more than one span may answer with */
public record SpanAttributesResponse(Map<String, String> attributes, @OmitEmpty boolean attributesOmitted) {}
