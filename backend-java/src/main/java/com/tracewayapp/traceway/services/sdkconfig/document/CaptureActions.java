package com.tracewayapp.traceway.services.sdkconfig.document;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/** What a capture asks its clients to do, as stored with it. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CaptureActions(Double lookbackSeconds, List<String> signals, Boolean replay) {
    public static final CaptureActions NONE = new CaptureActions(null, null, null);
}
