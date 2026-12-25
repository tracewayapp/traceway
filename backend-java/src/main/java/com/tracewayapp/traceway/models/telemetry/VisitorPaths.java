package com.tracewayapp.traceway.models.telemetry;

import com.tracewayapp.traceway.json.OmitEmpty;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The routes sessions moved through, as the nodes and links of a Sankey diagram, or the attributes to filter them by.
 *
 * @param suggestions null unless they were asked for; nodes and links are null when they were
 */
public record VisitorPaths(int sessions, @Nullable List<Node> nodes, @Nullable List<Link> links,
        @Nullable List<String> suggestions) {

    /** {@code kind} is route, other for the routes past the largest of a step, or exit. */
    public record Node(int step, String kind, @OmitEmpty String route, int sessions) {}

    /** {@code source} and {@code target} are positions in the nodes. */
    public record Link(int source, int target, int sessions) {}
}
