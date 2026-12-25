package com.tracewayapp.traceway.net;

import com.tracewayapp.traceway.util.IpAddresses;

/**
 * A Host header that differs from the URL. It is sent to {@code origin} only, so a redirect to another site never
 * inherits it, and never decides where the connection goes or which certificate name is checked.
 */
public record HostOverride(Url origin, String host) {
    /** Whether a Host header can hold it. */
    public static boolean canSend(String host) {
        return HttpWire.validHost(host);
    }

    boolean appliesTo(Url url) {
        return !url.host().equals(host) && sameOrigin(url, origin);
    }

    static boolean sameOrigin(Url a, Url b) {
        return a.scheme().equals(b.scheme()) && (a.host().equals(b.host()) || address(a).equals(address(b)));
    }

    /** {@code httpHostname}: addresses in canonical form, names in ASCII and lower case. */
    static String hostname(Url url) {
        String host = url.hostname();
        int zone = host.indexOf('%');
        byte[] ip = IpAddresses.parse(zone < 0 ? host : host.substring(0, zone));
        if (ip != null) {
            return IpAddresses.format(ip) + (zone < 0 ? "" : host.substring(zone));
        }
        String ascii = Idna.toAscii(host);
        return ascii == null ? host : Url.lowerAscii(ascii);
    }

    /** {@code httpAddress}. */
    static HostPort address(Url url) {
        String port = !url.port().isEmpty() ? url.port() : url.scheme().equals("https") ? "443" : "80";
        return new HostPort(hostname(url), port);
    }
}
