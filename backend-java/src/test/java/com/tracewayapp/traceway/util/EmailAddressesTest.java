package com.tracewayapp.traceway.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmailAddressesTest {
    @Test
    void acceptsWhatTheGoServerDoes() {
        assertTrue(EmailAddresses.isValid("a.b+c@example.com"));
        assertTrue(EmailAddresses.isValid("\"a b\"@example.com"));
        assertTrue(EmailAddresses.isValid("\u00e9@ex\u00e4mple.com"));
        assertFalse(EmailAddresses.isValid("a@b"));
        assertFalse(EmailAddresses.isValid("a b@example.com"));
    }

    @Test
    void anAddressCanBeOfAnyLength() {
        assertFalse(EmailAddresses.isValid("x".repeat(100_000)));
        assertTrue(EmailAddresses.isValid("x".repeat(100_000) + "@example.com"));
    }
}
