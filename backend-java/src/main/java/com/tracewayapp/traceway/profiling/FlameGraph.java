package com.tracewayapp.traceway.profiling;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.queries.text.GoStrings;
import com.tracewayapp.traceway.telemetry.read.ProfileReads.StackValue;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Folds stacks that start the same way into a tree, cut off where nobody could read it any more. */
public final class FlameGraph {
    private static final int MAX_DEPTH = 256;
    private static final int MAX_NODES = 60_000;
    private static final Comparator<Node> LARGEST_FIRST =
            Comparator.comparingLong(Node::value).reversed().thenComparing(Node::name, GoStrings::compare);

    /** @param self what this function counts itself, without the ones it calls */
    public record Node(String name, long value, long self, @OmitEmpty List<Node> children) {}

    private static final class Branch {
        private final Map<String, Branch> children = new LinkedHashMap<>();
        private long value;
        private long self;

        Node node(String name) {
            List<Node> nodes = children.entrySet().stream().map(child -> child.getValue().node(child.getKey()))
                    .sorted(LARGEST_FIRST).toList();
            return new Node(name, value, self, nodes);
        }
    }

    private final Branch root = new Branch();
    private int nodes;

    private FlameGraph() {}

    public static Node fold(List<StackValue> stacks) {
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
