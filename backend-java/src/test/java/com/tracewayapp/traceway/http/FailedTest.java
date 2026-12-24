package com.tracewayapp.traceway.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class FailedTest {
    @Test
    void anErrorSaysWhichStepItStopped() {
        IllegalArgumentException cause = new IllegalArgumentException("no such table: saved_filters");
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> Failed.to("list saved filters", () -> {
            throw cause;
        }));
        assertEquals("failed to list saved filters: no such table: saved_filters", error.getMessage());
        assertSame(cause, error.getCause());
    }

    @Test
    void anAnswerForTheCallerStaysOne() {
        HttpException refusal = HttpException.notFound("Dashboard not found");
        assertSame(refusal, assertThrows(HttpException.class, () -> Failed.to("load dashboard", () -> {
            throw refusal;
        })));
    }

    @Test
    void whatTheStepReadIsReturned() {
        assertEquals(3, Failed.to("count", () -> 3));
    }
}
