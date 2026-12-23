package com.tracewayapp.traceway.queries.promql.engine;

import java.util.List;
import java.util.function.BiPredicate;

/** Heaps that arrange their items as Go's container/heap does, which decides between equal ones. */
final class Ordering {
    private Ordering() {}

    static <T> void push(List<T> heap, T item, BiPredicate<T, T> less) {
        heap.add(item);
        int j = heap.size() - 1;
        while (j > 0) {
            int parent = (j - 1) / 2;
            if (!less.test(heap.get(j), heap.get(parent))) {
                break;
            }
            swap(heap, parent, j);
            j = parent;
        }
    }

    /** Restores the heap after its first item was replaced. */
    static <T> void sink(List<T> heap, BiPredicate<T, T> less) {
        int i = 0;
        while (true) {
            int child = 2 * i + 1;
            if (child >= heap.size()) {
                return;
            }
            if (child + 1 < heap.size() && less.test(heap.get(child + 1), heap.get(child))) {
                child++;
            }
            if (!less.test(heap.get(child), heap.get(i))) {
                return;
            }
            swap(heap, i, child);
            i = child;
        }
    }

    private static <T> void swap(List<T> list, int i, int j) {
        T t = list.get(i);
        list.set(i, list.get(j));
        list.set(j, t);
    }
}
