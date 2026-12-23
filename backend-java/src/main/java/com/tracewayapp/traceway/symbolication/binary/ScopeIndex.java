package com.tracewayapp.traceway.symbolication.binary;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

/** Finds the first of several scopes that covers an address, without looking at each of them. */
final class ScopeIndex {
    static final ScopeIndex EMPTY = new ScopeIndex(new Longs(), new int[0]);

    /** From each of these addresses on, up to the next one, the scope with the same index covers. */
    private final Longs starts;
    private final int[] owners;

    private ScopeIndex(Longs starts, int[] owners) {
        this.starts = starts;
        this.owners = owners;
    }

    private record Edge(long address, int scope, int change) {}

    /** @param ranges the pairs of start and end of each scope */
    static ScopeIndex of(List<Longs> ranges) {
        List<Edge> edges = new ArrayList<>();
        for (int scope = 0; scope < ranges.size(); scope++) {
            Longs pairs = ranges.get(scope);
            for (int i = 0; i < pairs.size(); i += 2) {
                if (Long.compareUnsigned(pairs.get(i), pairs.get(i + 1)) < 0) {
                    edges.add(new Edge(pairs.get(i), scope, 1));
                    edges.add(new Edge(pairs.get(i + 1), scope, -1));
                }
            }
        }
        if (edges.isEmpty()) {
            return EMPTY;
        }
        edges.sort(Comparator.comparingLong(edge -> edge.address ^ Long.MIN_VALUE));
        Longs starts = new Longs();
        int[] owners = new int[edges.size()];
        int[] open = new int[ranges.size()];
        PriorityQueue<Integer> candidates = new PriorityQueue<>();
        for (int i = 0; i < edges.size(); i++) {
            Edge edge = edges.get(i);
            open[edge.scope] += edge.change;
            if (edge.change > 0) {
                candidates.add(edge.scope);
            }
            if (i + 1 < edges.size() && edges.get(i + 1).address == edge.address) {
                continue;
            }
            while (!candidates.isEmpty() && open[candidates.peek()] == 0) {
                candidates.remove();
            }
            owners[starts.size()] = candidates.isEmpty() ? -1 : candidates.peek();
            starts.add(edge.address);
        }
        return new ScopeIndex(starts, owners);
    }

    /** @return the index of the scope, -1 when none covers the address */
    int at(long address) {
        int low = 0;
        int high = starts.size();
        while (low < high) {
            int middle = low + high >>> 1;
            if (Long.compareUnsigned(starts.get(middle), address) > 0) {
                high = middle;
            } else {
                low = middle + 1;
            }
        }
        return low == 0 ? -1 : owners[low - 1];
    }
}
