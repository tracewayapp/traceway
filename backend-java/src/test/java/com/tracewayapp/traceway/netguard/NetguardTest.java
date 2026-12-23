package com.tracewayapp.traceway.netguard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.tracewayapp.traceway.net.CallContext;
import com.tracewayapp.traceway.net.HostPort;
import com.tracewayapp.traceway.net.NetException;
import java.net.InetAddress;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class NetguardTest {
    @ParameterizedTest
    @CsvSource({
        "127.0.0.1,true", "10.1.2.3,true", "172.16.0.1,true", "172.32.0.1,false", "192.168.4.4,true",
        "169.254.169.254,true", "0.1.2.3,true", "100.64.0.1,true", "100.128.0.1,false", "224.0.0.5,true",
        "224.0.1.5,false", "8.8.8.8,false", "::1,true", "::,true", "fc00::1,true", "fd12::1,true", "fe80::1,true",
        "ff02::1,true", "ff01::1,true", "ff0e::1,false", "2606:4700::1111,false", "::ffff:127.0.0.1,true",
        "::ffff:8.8.8.8,false"})
    void classifiesAddresses(String ip, boolean isPrivate) throws Exception {
        assertEquals(isPrivate, Netguard.isPrivate(InetAddress.getByName(ip)));
    }

    @Test
    void validatesUrls() {
        assertNull(Netguard.validateUrl("http://127.0.0.1/", true));
        assertNull(Netguard.validateUrl(" https://192.0.2.1/x ", false));
        assertEquals("The URL is not valid.", Netguard.validateUrl("http://a b/", false));
        assertEquals("The URL must start with http:// or https://.", Netguard.validateUrl("ftp://example.com", false));
        assertEquals("The URL is missing a host.", Netguard.validateUrl("https:///path", false));
        assertEquals("The URL must point at a public address.", Netguard.validateUrl("http://[::1]:8080/", false));
        assertEquals("The host \"nothing.invalid\" could not be resolved.",
                Netguard.validateUrl("http://nothing.invalid/", false));
    }

    @Test
    void refusesPrivateAddressesAtDialTime() {
        try (CallContext ctx = CallContext.withTimeout(Duration.ofSeconds(5))) {
            NetException e = assertThrows(NetException.class, () -> Netguard.GUARDED.dial(ctx, new HostPort("127.0.0.1", 9)));
            assertEquals("destination \"127.0.0.1\" resolves to a private address", e.getMessage());
            e = assertThrows(NetException.class, () -> Netguard.GUARDED.dial(ctx, new HostPort("nothing.invalid", 9)));
            assertEquals("could not resolve \"nothing.invalid\"", e.getMessage());
        }
    }
}
