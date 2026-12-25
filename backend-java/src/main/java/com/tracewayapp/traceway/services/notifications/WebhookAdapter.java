package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.net.CallContext;
import com.tracewayapp.traceway.net.Headers;
import com.tracewayapp.traceway.net.HostOverride;
import com.tracewayapp.traceway.net.HttpClient;
import com.tracewayapp.traceway.net.NetException;
import com.tracewayapp.traceway.net.Url;
import com.tracewayapp.traceway.services.outbox.PermanentException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.jspecify.annotations.Nullable;

record WebhookAdapter(String url, String method, Map<String, String> headers, String secret) implements Adapter {
    /** The outbox's per-attempt budget: receivers such as Google Apps Script answer only after running. */
    static final Duration TIMEOUT = Duration.ofSeconds(30);
    static final int MAX_REDIRECTS = 3;

    @Override
    public String type() {
        return "webhook";
    }

    @Override
    public void validate() throws InvalidException {
        if (url.isEmpty()) {
            throw new InvalidException("webhook URL is required");
        }
        WebhookHost.of(headers);
    }

    @Override
    public void send(NotificationMessage msg) throws Exception {
        Map<String, String> payload = new TreeMap<>(Map.of("subject", msg.subject(), "body", msg.body(),
                "severity", msg.severity(), "ruleType", msg.ruleType(), "ruleName", msg.ruleName(), "url", msg.url(),
                "timestamp", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()));
        byte[] body = Json.encode(payload);
        String host;
        try {
            host = WebhookHost.of(headers);
        } catch (InvalidException e) {
            throw new PermanentException(e.getMessage());
        }
        try (CallContext ctx = CallContext.withTimeout(TIMEOUT)) {
            String target = url;
            for (int redirects = 0; ; redirects++) {
                Outbound.Response r = deliver(ctx, target, host, body);
                if (r.status() >= 400) {
                    throw refused(r.status());
                }
                String next = resendTarget(r.status(), r.url(), r.location());
                if (next == null) {
                    return;
                }
                if (redirects == MAX_REDIRECTS) {
                    throw new Exception("webhook redirected more than " + MAX_REDIRECTS + " times");
                }
                target = next;
            }
        }
    }

    /** The delivery carries the channel as it was, so a receiver that refuses it for good will refuse every retry. */
    private static Exception refused(int status) {
        String error = "webhook returned status " + status;
        return switch (status) {
            case 400, 401, 403, 404, 405, 410, 422 -> new PermanentException(error);
            default -> new Exception(error);
        };
    }

    private Outbound.Response deliver(CallContext ctx, String target, @Nullable String host, byte[] body) throws Exception {
        Headers out = new Headers();
        out.set("Content-Type", "application/json");
        HttpClient client = Outbound.WITHOUT_REDIRECTS;
        Url destination = parse(target);
        Url origin = parse(url);
        if (destination != null && origin != null && isTrusted(destination, origin)) {
            if (host != null) {
                client = Outbound.withoutRedirects(new HostOverride(destination, host));
            }
            headers.entrySet().stream().filter(header -> !WebhookHost.isHost(header.getKey()))
                    .forEach(header -> out.set(header.getKey(), header.getValue()));
            if (!secret.isEmpty()) {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                out.set("X-Traceway-Signature", "sha256=" + HexFormat.of().formatHex(mac.doFinal(body)));
            }
        }
        Map<String, String> flat = new LinkedHashMap<>();
        out.asMap().forEach((name, values) -> flat.put(name, values.getFirst()));
        try {
            return Outbound.send(client, ctx, method.isEmpty() ? "POST" : method, target, flat, body);
        } catch (HttpClient.RequestException e) {
            // Webhook URLs often carry a token, so the error may not repeat the URL.
            throw new Exception("webhook request failed: " + e.reason());
        } catch (NetException e) {
            throw new Exception("failed to create webhook request: " + e.getMessage());
        }
    }

    /** Where the payload must be sent again, or null when it arrived. */
    static String resendTarget(int status, Url from, String location) {
        if (location.isEmpty()) {
            return null;
        }
        Url next;
        try {
            next = from.resolve(location);
        } catch (Url.ParseException e) {
            return null;
        }
        return switch (status) {
            case 301, 307, 308 -> next.toString();
            // Anything but an https upgrade is the receiver pointing at its response (Apps Script): the payload arrived.
            case 302, 303 -> from.scheme().equals("http") && next.scheme().equals("https")
                    && sameSite(next.hostname(), from.hostname()) ? next.toString() : null;
            default -> null;
        };
    }

    private static @Nullable Url parse(String url) {
        try {
            return Url.parse(url);
        } catch (Url.ParseException e) {
            return null;
        }
    }

    /** Whether the target may see the credentials meant for the origin: never in the clear when the channel asks for https. */
    static boolean isTrusted(Url target, Url origin) {
        return sameSite(target.hostname(), origin.hostname())
                && (target.scheme().equals("https") || !origin.scheme().equals("https"));
    }

    static boolean sameSite(String host, String origin) {
        host = host.toLowerCase(Locale.ROOT);
        origin = origin.toLowerCase(Locale.ROOT);
        return host.equals(origin) || host.endsWith("." + origin);
    }
}
