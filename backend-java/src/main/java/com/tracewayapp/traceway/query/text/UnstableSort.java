package com.tracewayapp.traceway.query.text;

import java.util.List;
import java.util.function.BiPredicate;

/**
 * Go's {@code sort.Sort}, a pattern-defeating quicksort. It is not stable, so the order it leaves equal items in is
 * visible in results, and it accepts an order that is not strict, which {@link List#sort} refuses.
 */
public final class UnstableSort<T> {
    private static final int MAX_INSERTION = 12;
    private static final int MAX_STEPS = 5;
    private static final int SHORTEST_SHIFTING = 50;
    private static final int SHORTEST_NINTHER = 50;
    private static final int MAX_SWAPS = 12;

    private enum Hint { UNKNOWN, INCREASING, DECREASING }

    private final List<T> items;
    private final BiPredicate<T, T> less;
    private int swaps;

    private UnstableSort(List<T> items, BiPredicate<T, T> less) {
        this.items = items;
        this.less = less;
    }

    public static <T> void sort(List<T> items, BiPredicate<T, T> less) {
        new UnstableSort<>(items, less).sort(0, items.size(), 32 - Integer.numberOfLeadingZeros(items.size()));
    }

    private boolean less(int i, int j) {
        return less.test(items.get(i), items.get(j));
    }

    private void swap(int i, int j) {
        T item = items.get(i);
        items.set(i, items.get(j));
        items.set(j, item);
    }

    private void sort(int from, int to, int limit) {
        int a = from;
        int b = to;
        boolean balanced = true;
        boolean partitioned = true;
        while (true) {
            int length = b - a;
            if (length <= MAX_INSERTION) {
                insertionSort(a, b);
                return;
            }
            if (limit == 0) {
                heapSort(a, b);
                return;
            }
            if (!balanced) {
                breakPatterns(a, b);
                limit--;
            }
            int pivot = choosePivot(a, b);
            Hint hint = swaps == 0 ? Hint.INCREASING : swaps == MAX_SWAPS ? Hint.DECREASING : Hint.UNKNOWN;
            if (hint == Hint.DECREASING) {
                reverse(a, b);
                pivot = b - 1 - (pivot - a);
                hint = Hint.INCREASING;
            }
            if (balanced && partitioned && hint == Hint.INCREASING && partialInsertionSort(a, b)) {
                return;
            }
            if (a > 0 && !less(a - 1, pivot)) {
                a = partitionEqual(a, b, pivot);
                continue;
            }
            int middle = partition(a, b, pivot);
            partitioned = middle < 0;
            middle = partitioned ? ~middle : middle;
            int left = middle - a;
            int right = b - middle;
            balanced = Math.min(left, right) >= length / 8;
            if (left < right) {
                sort(a, middle, limit);
                a = middle + 1;
            } else {
                sort(middle + 1, b, limit);
                b = middle;
            }
        }
    }

    private void insertionSort(int a, int b) {
        for (int i = a + 1; i < b; i++) {
            for (int j = i; j > a && less(j, j - 1); j--) {
                swap(j, j - 1);
            }
        }
    }

    private void siftDown(int lo, int hi, int first) {
        int root = lo;
        while (true) {
            int child = 2 * root + 1;
            if (child >= hi) {
                return;
            }
            if (child + 1 < hi && less(first + child, first + child + 1)) {
                child++;
            }
            if (!less(first + root, first + child)) {
                return;
            }
            swap(first + root, first + child);
            root = child;
        }
    }

    private void heapSort(int a, int b) {
        int n = b - a;
        for (int i = (n - 1) / 2; i >= 0; i--) {
            siftDown(i, n, a);
        }
        for (int i = n - 1; i >= 0; i--) {
            swap(a, a + i);
            siftDown(0, i, a);
        }
    }

    /** The place of the pivot, as its complement when nothing had to move. */
    private int partition(int a, int b, int pivot) {
        swap(a, pivot);
        int i = a + 1;
        int j = b - 1;
        boolean moved = false;
        while (true) {
            while (i <= j && less(i, a)) {
                i++;
            }
            while (i <= j && !less(j, a)) {
                j--;
            }
            if (i > j) {
                swap(j, a);
                return moved ? j : ~j;
            }
            moved = true;
            swap(i++, j--);
        }
    }

    private int partitionEqual(int a, int b, int pivot) {
        swap(a, pivot);
        int i = a + 1;
        int j = b - 1;
        while (true) {
            while (i <= j && !less(a, i)) {
                i++;
            }
            while (i <= j && less(a, j)) {
                j--;
            }
            if (i > j) {
                return i;
            }
            swap(i++, j--);
        }
    }

    private boolean partialInsertionSort(int a, int b) {
        int i = a + 1;
        for (int step = 0; step < MAX_STEPS; step++) {
            while (i < b && !less(i, i - 1)) {
                i++;
            }
            if (i == b) {
                return true;
            }
            if (b - a < SHORTEST_SHIFTING) {
                return false;
            }
            swap(i, i - 1);
            if (i - a >= 2) {
                for (int j = i - 1; j >= 1 && less(j, j - 1); j--) {
                    swap(j, j - 1);
                }
            }
            if (b - i >= 2) {
                for (int j = i + 1; j < b && less(j, j - 1); j++) {
                    swap(j, j - 1);
                }
            }
        }
        return false;
    }

    private void breakPatterns(int a, int b) {
        int length = b - a;
        if (length < 8) {
            return;
        }
        long random = length;
        int mask = (1 << (32 - Integer.numberOfLeadingZeros(length))) - 1;
        int middle = a + length / 4 * 2;
        for (int i = middle - 1; i <= middle + 1; i++) {
            random ^= random << 13;
            random ^= random >>> 7;
            random ^= random << 17;
            int other = (int) (random & mask);
            swap(i, a + (other >= length ? other - length : other));
        }
    }

    /** Counts in {@link #swaps} how many of the probed items were out of order. */
    private int choosePivot(int a, int b) {
        swaps = 0;
        int quarter = (b - a) / 4;
        int i = a + quarter;
        int j = a + quarter * 2;
        int k = a + quarter * 3;
        if (b - a >= SHORTEST_NINTHER) {
            i = median(i - 1, i, i + 1);
            j = median(j - 1, j, j + 1);
            k = median(k - 1, k, k + 1);
        }
        return median(i, j, k);
    }

    private int median(int a, int b, int c) {
        int low = a;
        int middle = b;
        if (less(middle, low)) {
            swaps++;
            low = b;
            middle = a;
        }
        if (less(c, middle)) {
            swaps++;
            middle = c;
        }
        if (less(middle, low)) {
            swaps++;
            middle = low;
        }
        return middle;
    }

    private void reverse(int a, int b) {
        for (int i = a, j = b - 1; i < j; i++, j--) {
            swap(i, j);
        }
    }
}
