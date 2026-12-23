package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.http.Ctx;

/** {@code authserver.IssuerBaseURL / IssuerBaseURLFromRequest}. */
public final class Issuer {
    private Issuer() {}

    private static volatile Config config;

    public static void init(Config cfg) {
        config = cfg;
    }

    /** APP_BASE_URL without trailing slashes (empty when unset). */
    public static String baseUrl() {
        String s = config.appBaseURL;
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    /** APP_BASE_URL, else the origin the request came in on (X-Forwarded-Proto/Host honoured). */
    public static String baseUrl(Ctx c) {
        String base = baseUrl();
        if (!base.isEmpty()) {
            return base;
        }
        String scheme = "http";
        String proto = firstForwarded(c.header("X-Forwarded-Proto"));
        if (!proto.isEmpty()) {
            scheme = proto;
        } else if (c.tls()) {
            scheme = "https";
        }
        String host = firstForwarded(c.header("X-Forwarded-Host"));
        if (host.isEmpty()) {
            host = c.host();
        }
        if (host.isEmpty()) {
            return "";
        }
        return scheme + "://" + host;
    }

    static String firstForwarded(String header) {
        int i = header.indexOf(',');
        return (i >= 0 ? header.substring(0, i) : header).trim();
    }
}
