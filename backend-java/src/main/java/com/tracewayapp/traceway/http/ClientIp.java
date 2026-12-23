package com.tracewayapp.traceway.http;

import java.util.List;

/**
 * gin's {@code c.ClientIP()} with {@code SetTrustedProxies} and {@code TrustedPlatform}: the platform header when
 * set and present, else the right-most untrusted address of X-Forwarded-For / X-Real-IP when the peer is a trusted
 * proxy, else the peer.
 */
public final class ClientIp {
    private static final List<String> REMOTE_IP_HEADERS = List.of("X-Forwarded-For", "X-Real-IP");

    private final List<IpAddresses.Net> trusted;
    private final String trustedPlatformHeader;

    public ClientIp(List<IpAddresses.Net> trusted, String trustedPlatformHeader) {
        this.trusted = trusted;
        this.trustedPlatformHeader = trustedPlatformHeader == null ? "" : trustedPlatformHeader;
    }

    public List<IpAddresses.Net> trusted() {
        return trusted;
    }

    public String resolve(Ctx c) {
        if (!trustedPlatformHeader.isEmpty()) {
            String addr = c.header(trustedPlatformHeader);
            if (!addr.isEmpty()) {
                return addr;
            }
        }
        String remote = c.remoteIP();
        byte[] ip = IpAddresses.parse(remote);
        if (ip == null) {
            return "";
        }
        if (IpAddresses.containsAny(trusted, ip)) {
            for (String name : REMOTE_IP_HEADERS) {
                String value = String.join(",", c.headerValues(name));
                String fromHeader = validateHeader(value);
                if (fromHeader != null) {
                    return fromHeader;
                }
            }
        }
        return IpAddresses.format(ip);
    }

    private String validateHeader(String header) {
        if (header.isEmpty()) {
            return null;
        }
        String[] items = header.split(",", -1);
        for (int i = items.length - 1; i >= 0; i--) {
            String s = items[i].trim();
            byte[] ip = IpAddresses.parse(s);
            if (ip == null) {
                break;
            }
            if (i == 0 || !IpAddresses.containsAny(trusted, ip)) {
                return s;
            }
        }
        return null;
    }
}
