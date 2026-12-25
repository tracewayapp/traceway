package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.json.RawJson;
import org.jspecify.annotations.Nullable;

/** A way to reach the user, or what an existing one becomes. An edit keeps what it does not name. */
public record ContactMethodRequest(String methodType, @Nullable RawJson config, @Nullable Boolean enabled) {}
