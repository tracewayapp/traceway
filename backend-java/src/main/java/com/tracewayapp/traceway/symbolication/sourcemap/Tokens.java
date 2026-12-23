package com.tracewayapp.traceway.symbolication.sourcemap;

import java.util.Arrays;

/** The mappings of a source map, one array per field. Lines and columns are unsigned and count from zero. */
final class Tokens {
    static final int NONE = -1;

    private int[] line = new int[256];
    private int[] column = new int[256];
    private int[] source = new int[256];
    private int[] sourceLine = new int[256];
    private int[] sourceColumn = new int[256];
    private int[] name = new int[256];
    private int size;

    void add(int line, int column, int source, int sourceLine, int sourceColumn, int name) {
        if (size == this.line.length) {
            int grown = Math.max(size + 1, (int) Math.min(Integer.MAX_VALUE - 8L, size * 2L));
            this.line = Arrays.copyOf(this.line, grown);
            this.column = Arrays.copyOf(this.column, grown);
            this.source = Arrays.copyOf(this.source, grown);
            this.sourceLine = Arrays.copyOf(this.sourceLine, grown);
            this.sourceColumn = Arrays.copyOf(this.sourceColumn, grown);
            this.name = Arrays.copyOf(this.name, grown);
        }
        this.line[size] = line;
        this.column[size] = column;
        this.source[size] = source;
        this.sourceLine[size] = sourceLine;
        this.sourceColumn[size] = sourceColumn;
        this.name[size] = name;
        size++;
    }

    int size() {
        return size;
    }

    int line(int i) {
        return line[i];
    }

    int column(int i) {
        return column[i];
    }

    int source(int i) {
        return source[i];
    }

    int sourceLine(int i) {
        return sourceLine[i];
    }

    int sourceColumn(int i) {
        return sourceColumn[i];
    }

    int name(int i) {
        return name[i];
    }

    /** Compares the generated position of token {@code i} with the given one. */
    int compare(int i, int otherLine, int otherColumn) {
        int byLine = Integer.compareUnsigned(line[i], otherLine);
        return byLine != 0 ? byLine : Integer.compareUnsigned(column[i], otherColumn);
    }

    /** The first of the tokens at the greatest position that is not after the given one, or {@link #NONE}. */
    int floor(int otherLine, int otherColumn) {
        int low = 0;
        int high = size;
        while (low < high) {
            int middle = low + high >>> 1;
            if (compare(middle, otherLine, otherColumn) > 0) {
                high = middle;
            } else {
                low = middle + 1;
            }
        }
        int found = low - 1;
        while (found > 0 && compare(found - 1, line[found], column[found]) == 0) {
            found--;
        }
        return found;
    }

    /** Sorts by generated position; tokens at the same position keep their order. */
    void sort() {
        int sorted = 1;
        while (sorted < size && compare(sorted - 1, line[sorted], column[sorted]) <= 0) {
            sorted++;
        }
        if (sorted >= size) {
            return;
        }
        int[] order = sortedOrder();
        line = pick(line, order);
        column = pick(column, order);
        source = pick(source, order);
        sourceLine = pick(sourceLine, order);
        sourceColumn = pick(sourceColumn, order);
        name = pick(name, order);
    }

    private static int[] pick(int[] values, int[] order) {
        int[] picked = new int[order.length];
        for (int i = 0; i < order.length; i++) {
            picked[i] = values[order[i]];
        }
        return picked;
    }

    /** A bottom-up merge sort of the token numbers. */
    private int[] sortedOrder() {
        int[] from = new int[size];
        int[] to = new int[size];
        Arrays.setAll(from, i -> i);
        for (long width = 1; width < size; width *= 2) {
            for (long start = 0; start < size; start += 2 * width) {
                merge(from, to, (int) start, (int) Math.min(start + width, size), (int) Math.min(start + 2 * width, size));
            }
            int[] swap = from;
            from = to;
            to = swap;
        }
        return from;
    }

    private void merge(int[] from, int[] to, int start, int middle, int end) {
        int left = start;
        int right = middle;
        for (int i = start; i < end; i++) {
            boolean takeLeft = left < middle
                    && (right >= end || compare(from[left], line[from[right]], column[from[right]]) <= 0);
            to[i] = takeLeft ? from[left++] : from[right++];
        }
    }
}
