package com.tracewayapp.traceway.queries.promql.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiPredicate;

/**
 * Sorting and heaps with Go's outcome for orders that are not strict, such as Prometheus' order of values, in which a
 * NaN is less than another NaN. {@code List.sort} refuses such an order.
 */
final class Ordering {
    private static final int INSERTION_LIMIT = 12;

    private Ordering() {}

    static <T> void sort(List<T> list, BiPredicate<T, T> less) {
        if (list.size() <= INSERTION_LIMIT) {
            for (int i = 1; i < list.size(); i++) {
                for (int j = i; j > 0 && less.test(list.get(j), list.get(j - 1)); j--) {
                    swap(list, j, j - 1);
                }
            }
            return;
        }
        int middle = list.size() / 2;
        List<T> left = new ArrayList<>(list.subList(0, middle));
        List<T> right = new ArrayList<>(list.subList(middle, list.size()));
        sort(left, less);
        sort(right, less);
        int l = 0;
        int r = 0;
        for (int i = 0; i < list.size(); i++) {
            boolean takeRight = l == left.size() || r < right.size() && less.test(right.get(r), left.get(l));
            list.set(i, takeRight ? right.get(r++) : left.get(l++));
        }
    }

    /** {@code heap.Push} of Go's container/heap. */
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
