package com.tracewayapp.traceway.symbolicator.sourcemap.js;

import com.tracewayapp.traceway.config.Log;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.stream.IntStream;

/**
 * Which function encloses each position of a bundle, as the positions where the answer changes. Lines and columns count
 * from zero, columns in UTF-16 units, as source maps do.
 */
public final class FunctionScopes {
    private static final int FIELDS = 4;
    private static final int NO_NAME = -1;

    /** The scopes of a bundle that could not be read. */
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

    /** {@link #NONE} for a bundle that is no script or module, or not UTF-8. */
    public static FunctionScopes read(byte[] bundle) {
        if (!isUtf8(bundle)) {
            return NONE;
        }
        try {
            FunctionRanges ranges = FunctionScanner.scan(bundle);
            return ranges == null ? NONE : of(bundle, ranges);
        } catch (RuntimeException e) {
            // A bundle without function names must not cost the whole source map.
            Log.error("source map: reading the functions of a bundle failed", e);
            return NONE;
        }
    }

    private static boolean isUtf8(byte[] bundle) {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder();
        ByteBuffer in = ByteBuffer.wrap(bundle);
        CharBuffer unused = CharBuffer.allocate(8192);
        CoderResult result;
        do {
            result = decoder.decode(in, unused.clear(), true);
        } while (result.isOverflow());
        return !result.isError();
    }

    private static FunctionScopes of(byte[] src, FunctionRanges ranges) {
        Positions positions = Positions.of(src, ranges);
        long[] events = events(ranges);
        int[] changes = new int[64 * FIELDS];
        int size = 0;
        int[] open = new int[16];
        int depth = 0;
        int lastName = NO_NAME;
        for (int i = 0; i < events.length; ) {
            int at = (int) (events[i] >>> 32);
            for (; i < events.length && (int) (events[i] >>> 32) == at; i++) {
                boolean isStart = (int) events[i] < 0;
                int range = (int) events[i] & Integer.MAX_VALUE;
                if (isStart) {
                    if (depth == open.length) {
                        open = Arrays.copyOf(open, depth * 2);
                    }
                    open[depth++] = range;
                } else {
                    depth = close(open, depth, ranges.count() - 1 - range);
                }
            }
            int name = depth == 0 ? NO_NAME : ranges.name(open[depth - 1]);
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
     * The start and end of every range in source order, ends first. The upper half of an event is the offset, the sign of the
     * lower half marks a start, the rest is the range. At an end it counts from the last range, so of functions that end
     * together the innermost, which is on top of the stack, ends first.
     */
    private static long[] events(FunctionRanges ranges) {
        long[] events = new long[ranges.count() * 2];
        int size = 0;
        for (int i = 0; i < ranges.count(); i++) {
            if (ranges.start(i) < ranges.end(i)) {
                events[size++] = (long) ranges.start(i) << 32 | 0x80000000L | i;
                events[size++] = (long) ranges.end(i) << 32 | ranges.count() - 1 - i;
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

    /** Lines and columns of the offsets the ranges use, which are sorted. */
    private record Positions(int[] offsets, int[] lines, int[] columns) {
        int line(int offset) {
            return lines[Arrays.binarySearch(offsets, offset)];
        }

        int column(int offset) {
            return columns[Arrays.binarySearch(offsets, offset)];
        }

        static Positions of(byte[] src, FunctionRanges ranges) {
            int[] offsets = IntStream.range(0, ranges.count())
                    .flatMap(i -> IntStream.of(ranges.start(i), ranges.end(i), ranges.name(i))).sorted().distinct().toArray();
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
            return new Positions(offsets, lines, columns);
        }
    }
}
