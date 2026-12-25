package com.tracewayapp.traceway.services.sdkconfig.document;

import com.fasterxml.jackson.annotation.JsonInclude;

/** @param count how many matching records the step needs, within a sliding window of {@code periodSeconds} when that is set */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TriggerStep(
        @JsonInclude(JsonInclude.Include.ALWAYS) Matcher match,
        Double withinSeconds,
        Integer count,
        Double periodSeconds) {}
