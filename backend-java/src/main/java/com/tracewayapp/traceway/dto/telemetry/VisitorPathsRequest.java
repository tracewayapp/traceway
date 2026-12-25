package com.tracewayapp.traceway.dto.telemetry;

import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Which sessions the visitor paths follow, as the query string says it.
 *
 * @param depth how many steps: {@code 5}, {@code 10}, {@code 20}, {@code all}, or empty for the usual number
 * @param event keeps the sessions that sent this event, empty for all
 * @param filters the attributes the sessions must have, each as JSON
 * @param suggest {@code keys} or {@code values} to answer what sessions can be filtered by instead
 * @param key the attribute whose values are suggested
 * @param search a part of the suggested values
 */
public record VisitorPathsRequest(@Nullable Instant from, @Nullable Instant to, String depth, String event, List<String> filters,
        String suggest, String key, String search) {}
