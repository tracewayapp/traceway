package com.tracewayapp.traceway.web;

import com.tracewayapp.traceway.util.IpAddresses;
import java.util.Collections;
import java.util.List;

/**
 * The address of a client: what the header of the hosting platform says when one is configured and sent, else the last
 * address in {@code X-Forwarded-For} or {@code X-Real-IP} that is not a trusted proxy when the peer is one, else the peer.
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

    public String resolve(ApiRequest request) {
        if (!trustedPlatformHeader.isEmpty()) {
            String address = request.header(trustedPlatformHeader);
            if (!address.isEmpty()) {
                return address;
            }
        }
        byte[] ip = IpAddresses.parse(request.remoteAddress());
        if (ip == null) {
            return "";
        }
        if (IpAddresses.containsAny(trusted, ip)) {
            for (String name : REMOTE_IP_HEADERS) {
                String forwarded = lastUntrusted(String.join(",", Collections.list(request.getHeaders(name))));
                if (forwarded != null) {
                    return forwarded;
                }
            }
        }
        return IpAddresses.format(ip);
    }

    private String lastUntrusted(String header) {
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
