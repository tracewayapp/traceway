package com.tracewayapp.traceway.web;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.error.Failed;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
        ApiException refusal = ApiException.notFound("Dashboard not found");
        assertSame(refusal, assertThrows(ApiException.class, () -> Failed.to("load dashboard", () -> {
            throw refusal;
        })));
    }

    @Test
    void whatTheStepReadIsReturned() {
        assertEquals(3, Failed.to("count", () -> 3));
    }
}
