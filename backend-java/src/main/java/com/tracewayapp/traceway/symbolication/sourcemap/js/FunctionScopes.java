package com.tracewayapp.traceway.symbolication.sourcemap.js;

import java.util.Arrays;

/**
 * Which function encloses each position of a bundle, as the positions where the answer changes. Lines and columns count
 * from zero, columns in UTF-16 units, as source maps do.
 */
public final class FunctionScopes {
    private static final int FIELDS = 4;
    private static final int NO_NAME = -1;
    /** Deeply nested code recurses deeply; only the pages touched are ever committed. */
    private static final long STACK_BYTES = 512L << 20;

    /** The scopes of a bundle that could not be parsed. */
    public static final FunctionScopes NONE = new FunctionScopes(new int[0]);

    /** Line, column, name line and name column of each change; name line {@link #NO_NAME} outside every function. */
    private final int[] changes;

    private FunctionScopes(int[] changes) {
        this.changes = changes;
    }

    public int count() {
        return changes.length / FIELDS;
    }

    public int line(int i) {
        return changes[i * FIELDS];
    }

    public int column(int i) {
        return changes[i * FIELDS + 1];
    }

    public boolean isNamed(int i) {
        return changes[i * FIELDS + 2] != NO_NAME;
    }

    public int nameLine(int i) {
        return changes[i * FIELDS + 2];
    }

    public int nameColumn(int i) {
        return changes[i * FIELDS + 3];
    }

    /** Parses a UTF-8 bundle; {@link #NONE} when it is not a script or module goja would accept. */
    public static FunctionScopes parse(byte[] bundle) {
        FunctionScopes[] result = {NONE};
        Thread parser = new Thread(null, () -> result[0] = parseHere(bundle), "js-parser", STACK_BYTES);
        parser.setDaemon(true);
        parser.start();
        boolean interrupted = false;
        while (parser.isAlive()) {
            try {
                parser.join();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return result[0];
    }

    private static FunctionScopes parseHere(byte[] bundle) {
        try {
            return of(bundle, JsParser.parse(bundle));
        } catch (JsSyntaxException notAScript) {
            byte[] script = ModuleSyntax.blankOut(bundle);
            if (script == null) {
                return NONE;
            }
            try {
                return of(script, JsParser.parse(script));
            } catch (JsSyntaxException notAModule) {
                return NONE;
            }
        }
    }

    static FunctionScopes of(byte[] src, FunctionRanges ranges) {
        Positions positions = Positions.of(src, ranges);
        long[] events = events(positions, ranges);
        int[] changes = new int[64 * FIELDS];
        int size = 0;
        int[] open = new int[16];
        int depth = 0;
        int lastName = NO_NAME;
        for (int i = 0; i < events.length; ) {
            int at = (int) (events[i] >>> 32);
            for (; i < events.length && (int) (events[i] >>> 32) == at; i++) {
                int range = ranges.count() - 1 - ((int) events[i] & Integer.MAX_VALUE);
                if ((int) events[i] < 0) {
                    if (depth == open.length) {
                        open = Arrays.copyOf(open, depth * 2);
                    }
                    open[depth++] = range;
                } else {
                    depth = close(open, depth, range);
                }
            }
            int name = depth == 0 ? NO_NAME : positions.clamp(ranges.name(open[depth - 1]));
            if (size == 0 || name != lastName) {
                if (size + FIELDS > changes.length) {
                    changes = Arrays.copyOf(changes, changes.length * 2);
                }
                changes[size] = positions.line(at);
                changes[size + 1] = positions.column(at);
                changes[size + 2] = name == NO_NAME ? NO_NAME : positions.line(name);
                changes[size + 3] = name == NO_NAME ? NO_NAME : positions.column(name);
                size += FIELDS;
                lastName = name;
            }
        }
        return new FunctionScopes(Arrays.copyOf(changes, size));
    }

    /**
     * The start and end of every range in source order, ends first. The upper half of an event is the offset, the sign
     * of the lower half marks a start, the rest is the range counted from the end, so an outer range opens first.
     */
    private static long[] events(Positions positions, FunctionRanges ranges) {
        long[] events = new long[ranges.count() * 2];
        int size = 0;
        for (int i = 0; i < ranges.count(); i++) {
            int start = positions.clamp(ranges.start(i));
            int end = positions.clamp(ranges.end(i));
            if (start < end) {
                long range = ranges.count() - 1 - i;
                events[size++] = (long) start << 32 | 0x80000000L | range;
                events[size++] = (long) end << 32 | range;
            }
        }
        events = Arrays.copyOf(events, size);
        Arrays.sort(events);
        return events;
    }

    private static int close(int[] open, int depth, int range) {
        for (int i = depth - 1; i >= 0; i--) {
            if (open[i] == range) {
                System.arraycopy(open, i + 1, open, i, depth - i - 1);
                return depth - 1;
            }
        }
        return depth;
    }

    /** Lines and columns of the offsets the ranges use. */
    private static final class Positions {
        private final int[] offsets;
        private final int[] lines;
        private final int[] columns;
        private final int limit;

        private Positions(int[] offsets, int[] lines, int[] columns, int limit) {
            this.offsets = offsets;
            this.lines = lines;
            this.columns = columns;
            this.limit = limit;
        }

        /** goja gives some offsets inside a character; from the first one on, Go places every offset at the end. */
        int clamp(int offset) {
            return Math.min(offset, limit) == limit ? offsets[offsets.length - 1] : offset;
        }

        int line(int offset) {
            return lines[Arrays.binarySearch(offsets, offset)];
        }

        int column(int offset) {
            return columns[Arrays.binarySearch(offsets, offset)];
        }

        static Positions of(byte[] src, FunctionRanges ranges) {
            int[] offsets = new int[ranges.count() * 3 + 1];
            int size = 0;
            int limit = src.length;
            for (int i = 0; i < ranges.count(); i++) {
                for (int offset : new int[] {ranges.start(i), ranges.end(i), ranges.name(i)}) {
                    offsets[size++] = Math.min(offset, src.length);
                    if (offset < limit && (src[offset] & 0xC0) == 0x80) {
                        limit = offset;
                    }
                }
            }
            offsets[size] = src.length;
            offsets = Arrays.stream(offsets).sorted().distinct().toArray();
            int[] lines = new int[offsets.length];
            int[] columns = new int[offsets.length];
            int line = 0;
            int column = 0;
            for (int at = 0, next = 0; next < offsets.length; at++) {
                if (at == offsets[next]) {
                    lines[next] = line;
                    columns[next++] = column;
                }
                if (at < src.length) {
                    if (src[at] == '\n') {
                        line++;
                        column = 0;
                    } else if ((src[at] & 0xC0) != 0x80) {
                        column += (src[at] & 0xF8) == 0xF0 ? 2 : 1;
                    }
                }
            }
            return new Positions(offsets, lines, columns, limit);
        }
    }
}
