package com.tracewayapp.traceway.monitoring.report;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TotalsTest {
    @Test
    void aTotalThatFellWasReset() {
        assertEquals(5, Totals.added(10, 15));
        assertEquals(0, Totals.added(10, 10));
        assertEquals(3, Totals.added(10, 3));
    }
}
