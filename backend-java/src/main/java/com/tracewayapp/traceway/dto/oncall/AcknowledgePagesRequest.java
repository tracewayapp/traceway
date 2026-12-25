package com.tracewayapp.traceway.dto.oncall;

import java.util.List;
import org.jspecify.annotations.Nullable;

/** The pages to acknowledge together. */
public record AcknowledgePagesRequest(@Nullable List<@Nullable Long> ids) {}
