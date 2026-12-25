package com.tracewayapp.traceway.services.moveover;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Hands days to workers, newest first and each to one of them. */
final class DayQueue {
    private final AtomicReference<LocalDate> next;
    private final LocalDate oldest;

    private DayQueue(LocalDate newest, LocalDate oldest) {
        this.next = new AtomicReference<>(newest);
        this.oldest = oldest;
    }

    /** Returns when every worker has ended; the first failure keeps the others from starting another day and is thrown. */
    static void run(LocalDate newest, LocalDate oldest, int workers, Cancellation cancellation, Consumer<LocalDate> move) {
        DayQueue queue = new DayQueue(newest, oldest);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < workers; i++) {
            threads.add(Thread.ofPlatform().daemon().name("move-over " + (i + 1)).start(() -> queue.work(cancellation, move)));
        }
        for (Thread thread : threads) {
            while (thread.isAlive()) {
                try {
                    thread.join();
                } catch (InterruptedException e) {
                    cancellation.fail(e);
                }
            }
        }
        cancellation.rethrow();
    }

    private void work(Cancellation cancellation, Consumer<LocalDate> move) {
        try {
            while (!cancellation.requested()) {
                LocalDate day = next.getAndUpdate(current -> current.minusDays(1));
                if (day.isBefore(oldest)) {
                    return;
                }
                move.accept(day);
            }
        } catch (RuntimeException | Error e) {
            cancellation.fail(e);
        }
    }
}
