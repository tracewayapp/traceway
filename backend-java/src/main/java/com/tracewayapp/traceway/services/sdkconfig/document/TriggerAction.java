package com.tracewayapp.traceway.services.sdkconfig.document;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tracewayapp.traceway.json.OmitEmpty;
import java.util.List;
import java.util.Map;

/** @param signals an empty list means no signals (a replay-only clip) and is kept; the SDK reads a missing one as all of them */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TriggerAction(
        String type,
        Double lookbackSeconds,
        Double durationSeconds,
        List<String> signals,
        Boolean replay,
        @OmitEmpty String eventName,
        @OmitEmpty Map<String, String> attributes) {}
