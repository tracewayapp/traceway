package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.db.clickhouse.NativeBlock;
import org.jspecify.annotations.Nullable;

/** Rows of one upload in the columns of a block. */
abstract class NativeRows<C extends BlockPool.Columns> {
    private final BlockPool<C> pool;
    /** Null once they are given back: another upload may have them. */
    private @Nullable C columns;
    private int count;
    private int groupStart;

    NativeRows(BlockPool<C> pool, C columns) {
        this.pool = pool;
        this.columns = columns;
    }

    final C columns() {
        return columns;
    }

    final void counted() {
        count++;
    }

    public final int count() {
        return count;
    }

    public final boolean fits() {
        return columns.block().fits();
    }

    /** Writes what the rows since the last call share, now that it is known how many there are. */
    final void endGroup() {
        int rows = count - groupStart;
        groupStart = count;
        if (rows > 0) {
            writeShared(rows);
        }
    }

    abstract void writeShared(int rows);

    /** Writes what all rows share. */
    abstract void writeCommon(int rows);

    public final void insert() {
        if (count > 0) {
            byte[] block = toByteArray();
            // The write may wait for others, and the next upload can use the columns meanwhile.
            close();
            pool.insert(block, count);
        }
    }

    final byte[] toByteArray() {
        endGroup();
        writeCommon(count);
        NativeBlock block = columns.block();
        return block.toByteArray(count);
    }

    public final void close() {
        if (columns != null) {
            pool.giveBack(columns);
            columns = null;
        }
    }
}
