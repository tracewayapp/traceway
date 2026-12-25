package com.tracewayapp.traceway.dto.telemetry;

import java.util.List;
import org.jspecify.annotations.Nullable;

/** The issues to take back out of the archive. */
public record UnarchiveRequest(@Nullable List<String> hashes) {}
