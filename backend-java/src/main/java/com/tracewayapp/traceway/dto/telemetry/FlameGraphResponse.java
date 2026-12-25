package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.json.OmitEmpty;
import java.util.List;

/**
 * A function of a flame graph with the ones it calls, the largest first.
 *
 * @param self what the function counts itself, without the ones it calls
 */
public record FlameGraphResponse(String name, long value, long self, @OmitEmpty List<FlameGraphResponse> children) {}
