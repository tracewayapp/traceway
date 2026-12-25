package com.tracewayapp.traceway.db;

import com.tracewayapp.traceway.config.Log;
import java.util.ArrayList;
import java.util.List;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Work that depends on what a transaction wrote, such as waking a worker or telling the other instances. It runs once the
 * transaction has given its connection back: SQLite has a single one, which the work may need, and Spring's own
 * {@code afterCommit} still holds it.
 */
public final class AfterCommit {
    private static final ThreadLocal<List<Runnable>> DUE = ThreadLocal.withInitial(ArrayList::new);

    private AfterCommit() {}

    /** Runs the work after the current transaction, unless that is rolled back; at once when there is none. */
    public static void run(Runnable work) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            work.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED) {
                    DUE.get().add(work);
                }
            }
        });
    }

    /** What fails is reported: the transaction is done, and the rest of the work does not depend on it. */
    static void runDue() {
        List<Runnable> due = DUE.get();
        DUE.remove();
        for (Runnable work : due) {
            try {
                work.run();
            } catch (RuntimeException e) {
                Log.error("work after a commit failed", e);
            }
        }
    }
}
