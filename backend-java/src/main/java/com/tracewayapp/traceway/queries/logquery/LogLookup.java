package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Asks which labels, values or streams the lines of a range have.
 *
 * @param selectors a line matching any of them counts, none selects every line
 * @param start inclusive, and {@code end} exclusive
 */
public record LogLookup(UUID projectId, List<List<Matcher>> selectors, Instant start, Instant end, Interruption interruption) {}
