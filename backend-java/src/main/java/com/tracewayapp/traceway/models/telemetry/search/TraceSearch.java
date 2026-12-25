package com.tracewayapp.traceway.models.telemetry.search;

import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Which traces to find. Empty text and 0 do not narrow.
 *
 * @param isAcrossProjects keeps the traces with spans in at least two of the projects
 * @param through keeps the traces with a span in this project
 * @param text what the name of an entry point contains
 * @param isFailed keeps the traces with or without a failed span
 * @param minDuration in nanoseconds, like {@code maxDuration}
 */
public record TraceSearch(boolean isAcrossProjects, @Nullable UUID through, String text, String service, String traceId,
        @Nullable Boolean isFailed, long minDuration, long maxDuration, boolean isSlowestFirst) {}
