package com.tracewayapp.traceway.dto.slo;

import com.tracewayapp.traceway.json.RawJson;
import org.jspecify.annotations.Nullable;

/** An indicator to try before an objective is saved. */
public record SloPreviewRequest(String sliKind, @Nullable RawJson sliConfig, int bucketMinutes) {}
