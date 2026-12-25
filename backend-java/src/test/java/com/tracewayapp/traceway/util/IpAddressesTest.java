package com.tracewayapp.traceway.util;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IpAddressesTest {
    @Test
    void ipAddressesLikeGo() {
        assertEquals("::1", IpAddresses.format(IpAddresses.parse("::1")));
        assertEquals("10.0.0.1", IpAddresses.format(IpAddresses.parse("::ffff:10.0.0.1")));
        assertNull(IpAddresses.parse("010.0.0.1"));
        assertNull(IpAddresses.parse("1.2.3"));
        var nets = IpAddresses.parseNets(List.of("10.0.0.0/8", "::1"));
        assertTrue(IpAddresses.containsAny(nets, IpAddresses.parse("10.20.30.40")));
        assertTrue(IpAddresses.containsAny(nets, IpAddresses.parse("::1")));
        assertFalse(IpAddresses.containsAny(nets, IpAddresses.parse("11.0.0.1")));
        assertThrows(IllegalArgumentException.class, () -> IpAddresses.parseNets(List.of("nope")));
    }
}
