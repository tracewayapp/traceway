package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.dto.PageResponse.PageInfo;
import com.tracewayapp.traceway.models.telemetry.AiConversationStats;
import com.tracewayapp.traceway.models.telemetry.AiConversationThresholds;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** @param thresholds what is unusually long or expensive in the range */
public record AiConversationListResponse(List<AiConversationStats> data, PageInfo pagination,
        AiConversationThresholds thresholds, Facets facets) {

    /** What the range can be filtered by. Null when it could not be read. */
    public record Facets(@Nullable List<String> models, @Nullable List<String> tools) {}
}
