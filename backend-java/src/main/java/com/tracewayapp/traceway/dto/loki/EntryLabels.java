package com.tracewayapp.traceway.dto.loki;

import com.tracewayapp.traceway.json.OmitEmpty;
import java.util.Map;

/** The labels a line has besides those of its stream. */
public record EntryLabels(@OmitEmpty Map<String, String> structuredMetadata, @OmitEmpty Map<String, String> parsed) {}
