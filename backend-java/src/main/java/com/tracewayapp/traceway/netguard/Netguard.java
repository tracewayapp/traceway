package com.tracewayapp.traceway.netguard;

import com.tracewayapp.traceway.net.CallContext;
import com.tracewayapp.traceway.net.Dialer;
import com.tracewayapp.traceway.net.Dns;
import com.tracewayapp.traceway.net.NetException;
import com.tracewayapp.traceway.net.Url;
import com.tracewayapp.traceway.util.GoQuote;

import java.net.InetAddress;
import java.time.Duration;
import java.util.List;

/**
 * The private-address egress guard notification adapters and synthetic checks share. A destination is checked when it
 * is saved, for a readable message, and again when it is dialed, so a name cannot be pointed at a private address in
 * between (DNS rebinding).
 */
public final class Netguard {
    private Netguard() {}

    private static final Duration LOOKUP_TIMEOUT = Duration.ofSeconds(3);

    /** {@code ValidateURL}: null when the destination is allowed, else the message to show. */
    public static String validateUrl(String raw, boolean allowPrivate) {
        if (allowPrivate) {
            return null;
        }
        Url url;
        try {
            url = Url.parse(raw.strip());
        } catch (Url.ParseException e) {
            return "The URL is not valid.";
        }
        if (!url.scheme().equals("http") && !url.scheme().equals("https")) {
            return "The URL must start with http:// or https://.";
        }
        String host = url.hostname();
        return host.isEmpty() ? "The URL is missing a host." : validateHost(host);
    }

    /** {@code ValidateHost}: null when every address of the host is public, else the message to show. */
    public static String validateHost(String host) {
        try (CallContext ctx = CallContext.withTimeout(LOOKUP_TIMEOUT)) {
            boolean anyPrivate = Dns.lookup(ctx, host).stream().anyMatch(Netguard::isPrivate);
            return anyPrivate ? "The URL must point at a public address." : null;
        } catch (NetException e) {
            return "The host " + GoQuote.quote(host) + " could not be resolved.";
        }
    }

    /** {@code GuardedDialContext}: checks every resolved address, then dials exactly the first one. */
    public static final Dialer GUARDED = (ctx, address) -> {
        List<InetAddress> found;
        try {
            found = Dns.lookup(ctx, address.host());
        } catch (NetException e) {
            throw new NetException("could not resolve " + GoQuote.quote(address.host()), e);
        }
        if (found.stream().anyMatch(Netguard::isPrivate)) {
            throw new NetException("destination " + GoQuote.quote(address.host()) + " resolves to a private address");
        }
        return Dialer.dialAddress(ctx, found.getFirst(), address, ctx.remaining());
    };

    /** {@code IsPrivateIP}: loopback, private, link-local, unspecified, carrier-grade NAT and "this network" addresses. */
    public static boolean isPrivate(InetAddress ip) {
        byte[] b = ip.getAddress();
        int first = b[0] & 0xff;
        int second = b[1] & 0xff;
        boolean special = ip.isLoopbackAddress() || ip.isLinkLocalAddress() || ip.isAnyLocalAddress();
        if (b.length == 4) {
            return special || first == 0 || first == 10 || first == 172 && second >= 16 && second <= 31
                    || first == 192 && second == 168 || first == 100 && second >= 64 && second <= 127
                    || first == 224 && second == 0 && b[2] == 0;
        }
        boolean localMulticast = first == 0xff && ((second & 0x0f) == 1 || (second & 0x0f) == 2);
        return special || (first & 0xfe) == 0xfc || localMulticast;
    }
}
