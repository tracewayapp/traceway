package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.models.telemetry.VisitorPaths;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The routes sessions moved through, as the nodes and links of a Sankey diagram.
 *
 * @param suggestions null unless they were asked for; nodes and links are null when they were
 */
public record VisitorPathsResponse(int sessions, @Nullable List<VisitorPaths.Node> nodes, @Nullable List<VisitorPaths.Link> links,
        @Nullable List<String> suggestions) {
    public static VisitorPathsResponse of(VisitorPaths paths) {
        return new VisitorPathsResponse(paths.sessions(), paths.nodes(), paths.links(), paths.suggestions());
    }
}
