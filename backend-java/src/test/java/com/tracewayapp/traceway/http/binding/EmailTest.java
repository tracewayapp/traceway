package com.tracewayapp.traceway.http.binding;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class EmailTest {
    @Test
    void acceptsWhatGosValidatorDoes() {
        assertTrue(Binder.isEmail("a.b+c@example.com"));
        assertTrue(Binder.isEmail("\"a b\"@example.com"));
        assertTrue(Binder.isEmail("\u00e9@ex\u00e4mple.com"));
        assertFalse(Binder.isEmail("a@b"));
        assertFalse(Binder.isEmail("a b@example.com"));
    }

    @Test
    void anAddressCanBeOfAnyLength() {
        assertFalse(Binder.isEmail("x".repeat(100_000)));
        assertTrue(Binder.isEmail("x".repeat(100_000) + "@example.com"));
    }
}
