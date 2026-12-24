package com.tracewayapp.traceway.queries;

import com.tracewayapp.traceway.monitoring.Monitoring;
import java.util.function.Supplier;

/**
 * Runs work that recurses into a query. A query within its length limit can nest thousands of levels deep, more than the
 * stack of a request thread holds, so a long one gets a thread of its own with a large stack.
 */
public final class DeepStack {
    private static final int SHORT_QUERY = 1000;
    private static final long STACK_BYTES = 256L << 20;

    private DeepStack() {}

    /** @param length of the query; what it throws is thrown to the caller */
    public static <T> T call(int length, Supplier<T> work) {
        return length <= SHORT_QUERY ? work.get() : call(work);
    }

    /** For work that may recurse into what it reads, whatever the query. */
    public static <T> T call(Supplier<T> work) {
        if (Thread.currentThread() instanceof DeepThread) {
            return work.get();
        }
        DeepThread thread = new DeepThread(work);
        thread.start();
        boolean interrupted = false;
        while (true) {
            try {
                thread.join();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        if (thread.failure instanceof RuntimeException e) {
            throw e;
        }
        if (thread.failure instanceof Error e) {
            throw e;
        }
        @SuppressWarnings("unchecked")
        T result = (T) thread.result;
        return result;
    }

    private static final class DeepThread extends Thread {
        private final Runnable body;
        private Object result;
        private Throwable failure;

        DeepThread(Supplier<?> work) {
            super(null, null, "deep-query", STACK_BYTES);
            body = Monitoring.inherit(() -> {
                result = work.get();
            });
            setDaemon(true);
        }

        @Override
        public void run() {
            try {
                body.run();
            } catch (RuntimeException | Error e) {
                failure = e;
            }
        }
    }
}
