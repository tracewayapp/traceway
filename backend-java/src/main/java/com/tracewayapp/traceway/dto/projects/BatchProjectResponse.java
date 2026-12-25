package com.tracewayapp.traceway.dto.projects;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.projects.Project;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * What an app needs to send its telemetry to a project.
 *
 * @param status {@code created}, or {@code existing} when the organization had the project already
 */
public record BatchProjectResponse(UUID id, String name, String framework, String token,
        @OmitEmpty @Nullable String sourceMapToken, String backendUrl, String status) {

    public static BatchProjectResponse of(Project project, String status, String backendUrl) {
        return new BatchProjectResponse(project.id(), project.name(), project.framework(), project.token(),
                project.sourceMapToken(), backendUrl, status);
    }
}
