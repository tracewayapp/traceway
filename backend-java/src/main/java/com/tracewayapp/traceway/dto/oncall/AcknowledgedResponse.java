package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.json.OmitEmpty;
import org.jspecify.annotations.Nullable;

/** A page is acknowledged; {@code acknowledgedBy} is there when this very request did it. */
public record AcknowledgedResponse(@OmitEmpty @Nullable Integer acknowledgedBy, String status) {}
