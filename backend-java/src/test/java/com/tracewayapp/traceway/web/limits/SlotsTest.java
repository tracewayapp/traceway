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
        return waiting(slots, 1, wait, givenUp);
    }

    private static CompletableFuture<Outcome> waiting(Slots slots, int wanted, Duration wait, boolean givenUp)
            throws InterruptedException {
        CompletableFuture<Outcome> outcome = new CompletableFuture<>();
        Thread thread = Thread.ofVirtual().start(() -> outcome.complete(slots.take(wanted, wait, () -> givenUp)));
        while (thread.getState() != Thread.State.TIMED_WAITING && !outcome.isDone()) {
            Thread.sleep(1);
        }
        return outcome;
    }

    @Test
    void servesWaitersInTheirOrder() throws Exception {
        assertEquals(Outcome.TAKEN, slots.take(1, Duration.ZERO, () -> false));
        List<CompletableFuture<Outcome>> queue = new ArrayList<>(List.of(waiting(LONG, false), waiting(LONG, false)));
        assertEquals(Outcome.BUSY, slots.take(1, LONG, () -> false), "the queue is full");
        slots.release(1);
        assertEquals(Outcome.TAKEN, queue.getFirst().get(10, TimeUnit.SECONDS));
        assertEquals(false, queue.getLast().isDone());
        slots.release(1);
        assertEquals(Outcome.TAKEN, queue.getLast().get(10, TimeUnit.SECONDS));
        slots.release(1);
        assertEquals(0, slots.used());
    }

    @Test
    void stopsWaitingInTimeOrForAClientThatLeft() throws Exception {
        assertEquals(Outcome.TAKEN, slots.take(1, Duration.ZERO, () -> false));
        assertEquals(Outcome.BUSY, slots.take(1, Duration.ofMillis(20), () -> false));
        assertEquals(Outcome.GIVEN_UP, waiting(LONG, true).get(10, TimeUnit.SECONDS));
        slots.release(1);
        assertEquals(0, slots.used(), "whoever left holds nothing");
    }

    @Test
    void aLargeRequestWaitsForAllItsSlotsAndLetsNobodyPass() throws Exception {
        Slots several = new Slots(4, 8);
        assertEquals(Outcome.TAKEN, several.take(2, Duration.ZERO, () -> false));
        CompletableFuture<Outcome> large = waiting(several, 3, LONG, false);
        CompletableFuture<Outcome> small = waiting(several, 1, LONG, false);
        assertEquals(List.of(false, false), List.of(large.isDone(), small.isDone()));
        several.release(2);
        assertEquals(Outcome.TAKEN, large.get(10, TimeUnit.SECONDS));
        assertEquals(Outcome.TAKEN, small.get(10, TimeUnit.SECONDS));
        assertEquals(4, several.used());
    }

    @Test
    void whoeverStopsWaitingLetsTheNextOneIn() throws Exception {
        Slots several = new Slots(2, 8);
        assertEquals(Outcome.TAKEN, several.take(1, Duration.ZERO, () -> false));
        CompletableFuture<Outcome> large = waiting(several, 2, Duration.ofMillis(300), false);
        CompletableFuture<Outcome> small = waiting(several, 1, LONG, false);
        assertEquals(Outcome.BUSY, large.get(10, TimeUnit.SECONDS));
        assertEquals(Outcome.TAKEN, small.get(10, TimeUnit.SECONDS));
    }
}
