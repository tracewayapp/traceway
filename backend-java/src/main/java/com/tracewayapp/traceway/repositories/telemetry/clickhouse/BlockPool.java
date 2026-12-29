package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.db.clickhouse.InsertBlock;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.NativeBlock;
import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import org.jspecify.annotations.Nullable;

/**
 * Blocks that are filled with one upload after the other, so that their buffers are made and grown once. An upload has one only
 * while its rows are written into it, which waits for nothing: there are hardly ever more than CPUs.
 */
final class BlockPool<C extends BlockPool.Columns> {
    private static final int FEWEST = 4;

    private final InsertStatement insert;
    private final ClickHouseInserts clickHouseInserts;
    private final Declaration<C> declaration;
    private final BlockingQueue<C> unused =
            new ArrayBlockingQueue<>(Math.max(FEWEST, 2 * Runtime.getRuntime().availableProcessors()));

    interface Declaration<C> {
        C of(NativeBlock block) throws NativeBlock.OtherTypeException;
    }

    /** The columns of a block, each by its name. */
    abstract static class Columns {
        private final NativeBlock block;

        Columns(NativeBlock block) {
            this.block = block;
        }

        final NativeBlock block() {
            return block;
        }
    }

    BlockPool(InsertStatement insert, ClickHouseInserts clickHouseInserts, Declaration<C> declaration) {
        this.insert = insert;
        this.clickHouseInserts = clickHouseInserts;
        this.declaration = declaration;
    }

    /** Empty columns. Null when the table is not as expected or not known: an insert of single rows then says why. */
    @Nullable C take() {
        C columns = unused.poll();
        if (columns != null) {
            return columns;
        }
        try {
            return declaration.of(clickHouseInserts.block(insert));
        } catch (IOException | NativeBlock.OtherTypeException e) {
            return null;
        }
    }

    /** Whoever had the columns must not use them any more. */
    void giveBack(C columns) {
        if (!columns.block().isLarge()) {
            columns.block().clear();
            unused.offer(columns);
        }
    }

    void insert(InsertBlock block) {
        clickHouseInserts.insert(insert, block);
    }
}
