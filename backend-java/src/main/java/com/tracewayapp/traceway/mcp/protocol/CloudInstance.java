package com.tracewayapp.traceway.mcp.protocol;

import java.net.URI;
import java.net.URISyntaxException;

/** Whether an instance is Traceway Cloud, the only one that runs AI SRE. */
final class CloudInstance {
    private static final String HOST = "cloud.tracewayapp.com";

    private CloudInstance() {}

    static boolean matches(String url) {
        // For running a Cloud build locally.
        return matches(url, System.getenv("TRACEWAY_CLOUD_ORIGIN"));
    }

    /** @param extra one more origin to treat as Cloud, or null */
    static boolean matches(String url, String extra) {
        URI instance = parse(url);
        if (instance == null) {
            return false;
        }
        if (HOST.equalsIgnoreCase(instance.getHost())) {
            return true;
        }
        URI other = extra == null ? null : parse(extra);
        return other != null && instance.getScheme().equalsIgnoreCase(other.getScheme())
                && instance.getAuthority().equalsIgnoreCase(other.getAuthority());
    }

    private static URI parse(String url) {
        try {
            URI parsed = new URI(url.trim());
            return parsed.getScheme() == null || parsed.getHost() == null ? null : parsed;
        } catch (URISyntaxException e) {
            return null;
        }
    }
}
