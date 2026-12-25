package com.tracewayapp.traceway.web.limits;

import com.tracewayapp.traceway.web.limits.Slots.Outcome;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SlotsTest {
    private static final Duration LONG = Duration.ofMinutes(1);

    private final Slots slots = new Slots(1, 2);

    private CompletableFuture<Outcome> waiting(Duration wait, boolean givenUp) throws InterruptedException {
        CompletableFuture<Outcome> outcome = new CompletableFuture<>();
        Thread thread = Thread.ofVirtual().start(() -> outcome.complete(slots.take(wait, () -> givenUp)));
        while (thread.getState() != Thread.State.TIMED_WAITING && !outcome.isDone()) {
            Thread.sleep(1);
        }
        return outcome;
    }

    @Test
    void servesWaitersInTheirOrder() throws Exception {
        assertEquals(Outcome.TAKEN, slots.take(Duration.ZERO, () -> false));
        List<CompletableFuture<Outcome>> queue = new ArrayList<>(List.of(waiting(LONG, false), waiting(LONG, false)));
        assertEquals(Outcome.BUSY, slots.take(LONG, () -> false), "the queue is full");
        slots.release();
        assertEquals(Outcome.TAKEN, queue.getFirst().get(10, TimeUnit.SECONDS));
        assertEquals(false, queue.getLast().isDone());
        slots.release();
        assertEquals(Outcome.TAKEN, queue.getLast().get(10, TimeUnit.SECONDS));
        slots.release();
        assertEquals(0, slots.used());
    }

    @Test
    void stopsWaitingInTimeOrForAClientThatLeft() throws Exception {
        assertEquals(Outcome.TAKEN, slots.take(Duration.ZERO, () -> false));
        assertEquals(Outcome.BUSY, slots.take(Duration.ofMillis(20), () -> false));
        assertEquals(Outcome.GIVEN_UP, waiting(LONG, true).get(10, TimeUnit.SECONDS));
        slots.release();
        assertEquals(0, slots.used(), "whoever left holds nothing");
    }
}
