package com.tracewayapp.traceway.db.clickhouse;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;

/**
 * Rows of an insert as one block of the Native format.
 *
 * @param starts where in the bytes the values of each column start, behind its name and its type
 * @param ends   where they end
 */
public record InsertBlock(byte[] bytes, int rows, int[] starts, int[] ends) {
    /** What a block has of a column. */
    record Values(byte[] bytes, int start, int end, int rows) {}

    private Values values(int column) {
        return new Values(bytes, starts[column], ends[column], rows);
    }

    /** Whether {@link Joiner} knows all types of the insert. */
    public static boolean canJoin(InsertStatement insert, Map<String, ColumnType> types) {
        return insert.columns().stream().map(types::get).allMatch(type -> type != null && type.canJoin());
    }

    /** Makes one block of several, in a buffer that is grown once. */
    public static final class Joiner {
        private static final int KEPT_BYTES = 8 << 20;

        private final NativeOutput out = new NativeOutput();

        /**
         * A block with the rows of all blocks, one after the other, which stands until the next call. ClickHouse goes through
         * every column of every block, so 20,000 rows in blocks of a hundred take it up to three times as long.
         */
        public ByteBuffer join(InsertStatement insert, Map<String, ColumnType> types, List<InsertBlock> blocks) {
            out.clear();
            out.length(insert.columns().size());
            out.length(blocks.stream().mapToInt(InsertBlock::rows).sum());
            for (int i = 0; i < insert.columns().size(); i++) {
                int column = i;
                ColumnType type = types.get(insert.columns().get(i));
                out.heading(insert.columns().get(i), type);
                type.join(out, blocks.stream().map(block -> block.values(column)).toList());
            }
            return out.written();
        }

        /** Whether the buffer has grown so much that it is not worth keeping. */
        public boolean isLarge() {
            return out.written().capacity() > KEPT_BYTES;
        }
    }
}
