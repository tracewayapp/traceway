package com.tracewayapp.traceway.sdkconfig.document;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tracewayapp.traceway.json.OmitEmpty;

import java.util.List;

/** A condition (key, op, value or values) or exactly one of event, all, any and not. */
@HeldByPointer
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Matcher(
        BrowserEventMatcher event,
        @OmitEmpty String key,
        @OmitEmpty String op,
        Object value,
        @OmitEmpty List<Object> values,
        @OmitEmpty List<Matcher> all,
        @OmitEmpty List<Matcher> any,
        Matcher not) {}
