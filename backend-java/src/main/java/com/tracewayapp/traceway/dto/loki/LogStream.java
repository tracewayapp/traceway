package com.tracewayapp.traceway.dto.loki;

import java.util.List;
import java.util.Map;

/**
 * The lines that share a set of labels.
 *
 * @param values one array for each line: its nanoseconds since 1970 as text, the line, and {@link EntryLabels} when the client
 *     asked for them apart
 */
public record LogStream(Map<String, String> stream, List<List<Object>> values) {}
