package com.tracewayapp.traceway.middleware;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.HttpException;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.util.List;

/**
 * {@code middleware.Transactional}: buffers the request body (8 MB), opens a main-database transaction for the
 * handler ({@link Db#tx}), commits when the handler answered 2xx/3xx and rolls back otherwise. The response is only
 * released after the commit succeeded: a failed commit answers 500 with an empty body and the headers as they were
 * before the handler. Commit hooks ({@link Db#onCommit}) run after the commit and before the response leaves; a
 * failing hook is recorded and does not affect the others.
 */
@Singleton
public final class Transactional {
    private final Db db;

    @Inject
    Transactional(Db db) {
        this.db = db;
    }

    public void handle(Ctx c) throws Exception {
        Bodies.buffer(c, Bodies.MAX_TRANSACTIONAL_BODY_BYTES);
        Handle h;
        try {
            h = db.main().open();
            h.begin();
        } catch (RuntimeException e) {
            c.abortWithError(500, new IllegalStateException("begin transaction: " + e.getMessage(), e));
            return;
        }
        Ctx.Snapshot before = c.snapshot();
        c.set(Db.TX_KEY, h);
        try {
            try {
                c.next();
            } catch (HttpException refusal) {
                // Answered with the headers the handler has set so far.
                safeRollback(h);
                throw refusal;
            } catch (Throwable t) {
                safeRollback(h);
                c.discard(before);
                c.abortWithStatus(500);
                throw t;
            }
            int status = c.responseStatus();
            if (status >= 200 && status < 400) {
                try {
                    h.commit();
                } catch (RuntimeException e) {
                    safeRollback(h);
                    c.discard(before);
                    c.abortWithError(500, new IllegalStateException("commit transaction: " + e.getMessage(), e));
                    return;
                }
                runCommitHooks(c);
            } else {
                safeRollback(h);
            }
        } finally {
            c.set(Db.TX_KEY, null);
            try {
                h.close();
            } catch (RuntimeException e) {
                Log.error("closing a transaction handle", e);
            }
        }
    }

    private static void safeRollback(Handle h) {
        try {
            if (h.isInTransaction()) {
                h.rollback();
            }
        } catch (RuntimeException e) {
            Log.error("rolling back a transaction", e);
        }
    }

    private static void runCommitHooks(Ctx c) {
        List<Runnable> hooks = c.get(Db.TxHooks.KEY);
        if (hooks == null) {
            return;
        }
        for (Runnable hook : hooks) {
            try {
                hook.run();
            } catch (RuntimeException e) {
                c.error(new IllegalStateException("commit hook panicked: " + e, e));
            }
        }
        c.set(Db.TxHooks.KEY, null);
    }
}
