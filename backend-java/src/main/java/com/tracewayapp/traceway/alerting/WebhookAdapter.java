package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.json.GoJson;
import java.net.URI;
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
    }

    @Override
    public void send(NotificationMessage msg) throws Exception {
        Map<String, String> payload = new TreeMap<>(Map.of("subject", msg.subject(), "body", msg.body(),
                "severity", msg.severity(), "ruleType", msg.ruleType(), "ruleName", msg.ruleName(), "url", msg.url(),
                "timestamp", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()));
        byte[] body = GoJson.encode(payload);
        Instant deadline = Instant.now().plus(TIMEOUT);
        String target = url;
        for (int redirects = 0; ; redirects++) {
            Outbound.Response r = deliver(target, body, Duration.between(Instant.now(), deadline));
            if (r.status() >= 400) {
                throw new Exception("webhook returned status " + r.status());
            }
            String next = resendTarget(target, r);
            if (next == null) {
                return;
            }
            if (redirects == MAX_REDIRECTS) {
                throw new Exception("webhook redirected more than " + MAX_REDIRECTS + " times");
            }
            target = next;
        }
    }

    private Outbound.Response deliver(String target, byte[] body, Duration left) throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("Content-Type", "application/json");
        if (sameSite(host(target), host(url))) {
            headers.forEach((k, v) -> {
                out.keySet().removeIf(k::equalsIgnoreCase);
                out.put(k, v);
            });
            if (!secret.isEmpty()) {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                out.keySet().removeIf("X-Traceway-Signature"::equalsIgnoreCase);
                out.put("X-Traceway-Signature", "sha256=" + HexFormat.of().formatHex(mac.doFinal(body)));
            }
        }
        try {
            return Outbound.client.send(method.isEmpty() ? "POST" : method, target, out, body,
                    left.isPositive() ? left : Duration.ofMillis(1), false);
        } catch (Outbound.RequestException e) {
            // Webhook URLs often carry a token, so the error may not repeat the URL.
            throw new Exception("webhook request failed: " + e.getMessage());
        }
    }

    /** Where the payload must be sent again, or null when it arrived. */
    static String resendTarget(String from, Outbound.Response r) {
        if (r.location() == null || r.location().isEmpty()) {
            return null;
        }
        URI next;
        URI origin;
        try {
            origin = URI.create(from);
            next = origin.resolve(r.location());
        } catch (IllegalArgumentException e) {
            return null;
        }
        return switch (r.status()) {
            case 301, 307, 308 -> next.toString();
            // Anything but an https upgrade is the receiver pointing at its response (Apps Script): the payload arrived.
            case 302, 303 -> "http".equalsIgnoreCase(origin.getScheme()) && "https".equalsIgnoreCase(next.getScheme())
                    && sameSite(next.getHost(), origin.getHost()) ? next.toString() : null;
            default -> null;
        };
    }

    private static String host(String url) {
        try {
            String host = URI.create(url).getHost();
            return host == null ? "" : host;
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    static boolean sameSite(String host, String origin) {
        host = host == null ? "" : host.toLowerCase(Locale.ROOT);
        origin = origin == null ? "" : origin.toLowerCase(Locale.ROOT);
        return host.equals(origin) || host.endsWith("." + origin);
    }
}
