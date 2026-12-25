package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.net.HostOverride;
import com.tracewayapp.traceway.net.Idna;
import com.tracewayapp.traceway.net.Url;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** The {@code Host} among the headers of a webhook, for a receiver behind a proxy that goes by the name. */
final class WebhookHost {
    private static final String INVALID = "invalid webhook Host header";

    private WebhookHost() {}

    static boolean isHost(String header) {
        return header.equalsIgnoreCase("Host");
    }

    /** @return the host to send, null when the headers name none */
    static @Nullable String of(Map<String, String> headers) throws Adapter.InvalidException {
        List<String> values = headers.entrySet().stream().filter(e -> isHost(e.getKey())).map(Map.Entry::getValue).toList();
        if (values.size() > 1) {
            throw new Adapter.InvalidException("specify Host only once in webhook headers");
        }
        String host = values.isEmpty() ? "" : values.getFirst().replaceAll("^[ \t]+|[ \t]+$", "");
        return host.isEmpty() ? null : checked(host);
    }

    private static String checked(String host) throws Adapter.InvalidException {
        Url url;
        try {
            url = Url.parse("http://" + host);
        } catch (Url.ParseException e) {
            throw new Adapter.InvalidException(INVALID);
        }
        String name = url.hostname();
        // The URL parser lets these through.
        if (!url.host().equals(host) || name.isEmpty() || name.chars().anyMatch(c -> "<>\"]".indexOf(c) >= 0)) {
            throw new Adapter.InvalidException(INVALID);
        }
        String sent = host;
        if (!StandardCharsets.US_ASCII.newEncoder().canEncode(name)) {
            String ascii = host.startsWith("[") ? null : Idna.toAscii(name);
            if (ascii == null || ascii.isEmpty()) {
                throw new Adapter.InvalidException(INVALID);
            }
            sent = url.port().isEmpty() ? ascii : ascii + ":" + url.port();
        }
        if (!HostOverride.canSend(sent)) {
            throw new Adapter.InvalidException(INVALID);
        }
        return sent;
    }
}
