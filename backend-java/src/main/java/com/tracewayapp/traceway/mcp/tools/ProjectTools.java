package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.mcp.api.ApiException;
import com.tracewayapp.traceway.mcp.json.ToolInput;

import java.util.List;

/** The projects the caller can reach. */
final class ProjectTools {
    static final List<Tool> READ = List.of(
            Tool.of("list_projects", Effect.READ, """
                    List the projects the authenticated user can access. Use it to find a project_id and as a \
                    cheap auth check.""",
                    NoInput.class, Projects.class, ProjectTools::list));

    private ProjectTools() {}

    @ToolInput
    record NoInput() {}

    record Projects(List<Project> projects, @OmitEmpty String defaultProjectId) {}

    record Project(String id, String name) {}

    record OwnedProject(String id, long organizationId) {}

    private static Projects list(ToolCall call, NoInput in) throws ApiException {
        return new Projects(call.api().list("/api/projects", Project.class), "");
    }

    /** The organization a project belongs to. */
    static long organizationOf(ToolCall call, String projectId) throws ApiException {
        return call.api().list("/api/projects", OwnedProject.class).stream()
                .filter(project -> project.id.equals(projectId))
                .mapToLong(OwnedProject::organizationId).filter(id -> id != 0).findFirst().orElseThrow(ApiException::notFound);
    }
}
