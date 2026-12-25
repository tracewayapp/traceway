package com.tracewayapp.traceway.services.profiling;

import com.tracewayapp.traceway.dto.telemetry.FlameGraphResponse;
import com.tracewayapp.traceway.query.text.ByteText;
import com.tracewayapp.traceway.repositories.telemetry.ProfileReads.StackValue;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Folds stacks that start the same way into a tree, cut off where nobody could read it any more. */
final class FlameGraph {
    private static final int MAX_DEPTH = 256;
    private static final int MAX_NODES = 60_000;
    private static final Comparator<FlameGraphResponse> LARGEST_FIRST =
            Comparator.comparingLong(FlameGraphResponse::value).reversed()
                    .thenComparing(FlameGraphResponse::name, ByteText::compare);

    private static final class Branch {
        private final Map<String, Branch> children = new LinkedHashMap<>();
        private long value;
        private long self;

        FlameGraphResponse node(String name) {
            List<FlameGraphResponse> nodes = children.entrySet().stream().map(child -> child.getValue().node(child.getKey()))
                    .sorted(LARGEST_FIRST).toList();
            return new FlameGraphResponse(name, value, self, nodes);
        }
    }

    private final Branch root = new Branch();
    private int nodes;

    private FlameGraph() {}

    static FlameGraphResponse fold(List<StackValue> stacks) {
        FlameGraph graph = new FlameGraph();
        stacks.forEach(graph::add);
        return graph.root.node("root");
    }

    private void add(StackValue stack) {
        root.value += stack.value();
        Branch branch = root;
        for (String frame : stack.stack().subList(0, Math.min(stack.stack().size(), MAX_DEPTH))) {
            Branch child = branch.children.get(frame);
            if (child == null) {
                if (nodes == MAX_NODES) {
                    return;
                }
                nodes++;
                child = new Branch();
                branch.children.put(frame, child);
            }
            child.value += stack.value();
            branch = child;
        }
        if (branch != root) {
            branch.self += stack.value();
        }
    }
}
