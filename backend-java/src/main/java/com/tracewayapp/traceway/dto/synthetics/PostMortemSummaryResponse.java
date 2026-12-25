package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.models.synthetics.PostMortem;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** A post-mortem in a list, without its text. */
public record PostMortemSummaryResponse(int id, int organizationId, @Nullable UUID projectId, @Nullable Integer incidentId,
        String title, List<String> tags, @Nullable Integer createdBy, @Nullable Integer updatedBy, Instant createdAt,
        Instant updatedAt, @Nullable String createdByName, @Nullable String updatedByName) {

    public static PostMortemSummaryResponse of(PostMortem.ListItem document) {
        return new PostMortemSummaryResponse(document.id(), document.organizationId(), document.projectId(),
                document.incidentId(), document.title(), document.tags(), document.createdBy(), document.updatedBy(),
                document.createdAt(), document.updatedAt(), document.createdByName(), document.updatedByName());
    }
}
