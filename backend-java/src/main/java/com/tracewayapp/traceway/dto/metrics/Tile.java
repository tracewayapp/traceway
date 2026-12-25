package com.tracewayapp.traceway.dto.metrics;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A chart of the home page or of a fixed metrics page, with its current value.
 *
 * @param trend null when no server reported the metric
 * @param servers left out of a tile that is not split by server
 * @param change24h the change against the range before, in percent; 0 when there is nothing to compare with
 * @param status {@code healthy}, {@code warning} or {@code critical}
 */
public record Tile(String id, String name, double value, String unit, @Nullable List<TimePoint> trend,
        @OmitEmpty @Nullable List<TileServer> servers, double change24h, String status) {}
