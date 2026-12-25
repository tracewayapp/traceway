package com.tracewayapp.traceway.services.authserver;

import com.tracewayapp.traceway.util.Quoting;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.UriReference;
import com.tracewayapp.traceway.util.UrlText;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/** The addresses that clients register and get their answers at. */
final class RedirectUris {
    static final int MAX_URL_BYTES = 2048;
    private static final Set<String> FORBIDDEN_SCHEMES = Set.of("javascript", "data", "vbscript", "file", "blob", "about");
    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "::1");

    private RedirectUris() {}

    /** Why a client may not register this address; null when it may. */
    static @Nullable String problem(String address) {
        if (address.isEmpty() || Strings.utf8Length(address) > MAX_URL_BYTES) {
            return "redirect_uri must be a non-empty URL of at most 2048 characters";
        }
        String quoted = "redirect_uri " + Quoting.quote(address);
        UriReference uri = UriReference.parse(address);
        if (uri == null) {
            return quoted + " is not a valid URL";
        }
        if (uri.scheme().isEmpty()) {
            return quoted + " must be absolute";
        }
        if (!uri.fragment().isEmpty()) {
            return quoted + " must not contain a fragment";
        }
        return switch (uri.scheme()) {
            case "https" -> uri.host().isEmpty() ? quoted + " must have a host" : null;
            case "http" -> LOOPBACK.contains(uri.hostname()) ? null : quoted + ": http is only allowed for loopback addresses";
            default -> FORBIDDEN_SCHEMES.contains(uri.scheme())
                    ? quoted + ": scheme " + Quoting.quote(uri.scheme()) + " is not allowed" : null;
        };
    }

    /**
     * Whether a client registered this address. An app that listens on the loopback interface gets another port each time, so
     * there any port will do (RFC 8252 section 7.3).
     */
    static boolean isRegistered(List<String> registered, String presented) {
        if (registered.contains(presented)) {
            return true;
        }
        UriReference uri = loopbackHttp(presented);
        return uri != null && registered.stream().map(RedirectUris::loopbackHttp)
                .anyMatch(known -> known != null && known.hostname().equals(uri.hostname()) && known.path().equals(uri.path()));
    }

    private static @Nullable UriReference loopbackHttp(String address) {
        UriReference uri = UriReference.parse(address);
        return uri != null && uri.scheme().equals("http") && LOOPBACK.contains(uri.hostname()) ? uri : null;
    }

    /** The address with an answer for the client, and the state it asked to get back. */
    static String withAnswer(String address, String name, String value, String state) {
        Map<String, List<String>> parameters = new TreeMap<>(Map.of(name, List.of(value)));
        if (!state.isEmpty()) {
            parameters.put("state", List.of(state));
        }
        return address + (address.contains("?") ? "&" : "?") + UrlText.encodeQuery(parameters);
    }
}
