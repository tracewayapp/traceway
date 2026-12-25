package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.models.synthetics.HttpCheckConfig;
import com.tracewayapp.traceway.net.Headers;
import com.tracewayapp.traceway.net.Idna;
import com.tracewayapp.traceway.net.Url;
import java.util.List;

/**
 * The Host header an HTTP check sets for itself, checked when it is saved and again when it runs.
 *
 * @param value the host to send, or null when the check sets none
 * @param error the message for a header that cannot be used, or null
 */
public record HostHeader(String value, String error) {
    private static final HostHeader INVALID =
            new HostHeader(null, "The Host header must contain a hostname or IP address and an optional port.");

    public static HostHeader of(HttpCheckConfig cfg) {
        List<String> values = cfg.headers() == null ? List.of() : cfg.headers().entrySet().stream()
                .filter(e -> Headers.canonical(e.getKey()).equals("Host"))
                .map(e -> e.getValue() == null ? "" : e.getValue()).toList();
        if (values.size() > 1) {
            return new HostHeader(null, "Specify Host only once in the request headers.");
        }
        if (cfg.auth().type().equals("header") && Headers.canonical(cfg.auth().headerName()).equals("Host")) {
            return check(cfg.auth().headerValue());
        }
        return values.isEmpty() ? new HostHeader(null, null) : check(values.getFirst());
    }

    private static HostHeader check(String raw) {
        String host = raw.replaceAll("^[ \t]+|[ \t]+$", "");
        Url url;
        try {
            url = Url.parse("http://" + host);
        } catch (Url.ParseException e) {
            return INVALID;
        }
        String name = url.hostname();
        // The URL parser lets these through, and then the request would carry an empty Host.
        if (!url.host().equals(host) || name.chars().anyMatch(c -> "<>\"]".indexOf(c) >= 0)) {
            return INVALID;
        }
        String ascii = Idna.toAscii(name);
        if (ascii == null || ascii.isEmpty()) {
            return INVALID;
        }
        if (ascii.equals(name)) {
            return new HostHeader(host, null);
        }
        return new HostHeader(url.port().isEmpty() ? ascii : ascii + ":" + url.port(), null);
    }
}
