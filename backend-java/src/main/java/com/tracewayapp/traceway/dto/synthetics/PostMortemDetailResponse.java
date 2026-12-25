package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.models.synthetics.PostMortem;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** A post-mortem with the names of its authors, null for accounts that are gone. */
public record PostMortemDetailResponse(int id, int organizationId, @Nullable UUID projectId, @Nullable Integer incidentId,
        String title, String contentMd, List<String> tags, @Nullable Integer createdBy, @Nullable Integer updatedBy,
        Instant createdAt, Instant updatedAt, @Nullable String createdByName, @Nullable String updatedByName) {

    public static PostMortemDetailResponse of(PostMortem.Detail document) {
        return new PostMortemDetailResponse(document.id(), document.organizationId(), document.projectId(),
                document.incidentId(), document.title(), document.contentMd(), document.tags(), document.createdBy(),
                document.updatedBy(), document.createdAt(), document.updatedAt(), document.createdByName(),
                document.updatedByName());
    }
}
