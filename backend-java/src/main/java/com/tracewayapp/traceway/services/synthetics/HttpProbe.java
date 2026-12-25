package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.synthetics.HttpCheckConfig;
import com.tracewayapp.traceway.models.synthetics.HttpCheckConfig.Assertions;
import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import com.tracewayapp.traceway.net.CallContext;
import com.tracewayapp.traceway.net.Headers;
import com.tracewayapp.traceway.net.HostOverride;
import com.tracewayapp.traceway.net.HttpClient;
import com.tracewayapp.traceway.net.NetException;
import com.tracewayapp.traceway.net.Netguard;
import com.tracewayapp.traceway.query.text.QueryRegex;
import com.tracewayapp.traceway.util.Quoting;
import com.tracewayapp.traceway.util.Utf8;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import tools.jackson.core.JacksonException;

/** Sends one HTTP request and checks the answer. */
final class HttpProbe implements Probe {
    /** How much of an answer the body assertions see; a probe must not buffer a large download. */
    private static final int MAX_BODY_BYTES = 1 << 20;

    private final boolean allowPrivateTargets;

    HttpProbe(boolean allowPrivateTargets) {
        this.allowPrivateTargets = allowPrivateTargets;
    }

    static String method(HttpCheckConfig cfg) {
        String method = cfg.method().strip().toUpperCase(Locale.ROOT);
        return method.isEmpty() ? "GET" : method;
    }

    @Override
    public ProbeResult run(CallContext ctx, SyntheticCheck check) {
        HttpCheckConfig cfg;
        try {
            cfg = RawJson.decode(check.config(), HttpCheckConfig.class);
        } catch (JacksonException e) {
            return ProbeResult.down(0, "invalid check config: " + e.getMessage());
        }
        HttpClient.Request request;
        try {
            request = HttpClient.Request.of(method(cfg), cfg.url(), cfg.body().getBytes(StandardCharsets.UTF_8));
        } catch (NetException e) {
            return ProbeResult.down(0, "invalid request: " + e.getMessage());
        }
        setHeaders(request.headers(), cfg);

        HttpClient.Options options = HttpClient.Options.DEFAULT
                .withRedirects(cfg.followRedirects()).withoutTlsVerification(cfg.skipTlsVerify());
        if (!allowPrivateTargets) {
            // Checked when dialing, so a name that was public when the check was saved cannot be pointed inside later.
            options = options.guardedBy(Netguard.GUARDED);
        }
        if (request.headers().has("Host")) {
            HostHeader host = HostHeader.of(cfg);
            if (host.error() != null) {
                return ProbeResult.down(0, host.error());
            }
            request.headers().del("Host");
            options = options.withHost(new HostOverride(request.url(), host.value()));
        }

        long started = System.nanoTime();
        try (HttpClient.Response response = new HttpClient(options).send(ctx, request)) {
            byte[] body = null;
            String error = "";
            try {
                body = response.body().readNBytes(MAX_BODY_BYTES);
            } catch (IOException e) {
                error = "failed to read response body: " + NetException.text(e);
            }
            double latency = Probe.millisSince(started);
            int tlsDays = Probe.daysLeft(response.peer());
            if (body != null) {
                error = String.join("; ", failures(cfg.assertions(), response.status(), body, latency, tlsDays));
            }
            ProbeResult result = error.isEmpty() ? ProbeResult.up(latency) : ProbeResult.down(latency, error);
            return result.withAnswer(response.status(), tlsDays);
        } catch (HttpClient.RequestException e) {
            return ProbeResult.down(Probe.millisSince(started), e.getMessage());
        }
    }

    private static void setHeaders(Headers headers, HttpCheckConfig cfg) {
        if (cfg.headers() != null) {
            cfg.headers().forEach((name, value) -> {
                if (!name.isBlank()) {
                    headers.set(name, value == null ? "" : value);
                }
            });
        }
        if (!cfg.body().isEmpty() && !cfg.bodyContentType().isEmpty() && headers.get("Content-Type").isEmpty()) {
            headers.set("Content-Type", cfg.bodyContentType());
        }
        HttpCheckConfig.Auth auth = cfg.auth();
        switch (auth.type()) {
            case "basic" -> headers.set("Authorization", "Basic " + Base64.getEncoder()
                    .encodeToString((auth.username() + ":" + auth.password()).getBytes(StandardCharsets.UTF_8)));
            case "bearer" -> headers.set("Authorization", "Bearer " + auth.token());
            case "header" -> {
                if (!auth.headerName().isEmpty()) {
                    headers.set(auth.headerName(), auth.headerValue());
                }
            }
            default -> { }
        }
        if (headers.get("User-Agent").isEmpty()) {
            headers.set("User-Agent", "Traceway-Synthetics/1.0");
        }
        headers.set("X-Traceway-Synthetics", "1");
    }

    /** {@code tlsDays} is -1 for an answer that did not come over TLS. */
    static List<String> failures(Assertions want, int status, byte[] body, double latencyMs, int tlsDays) {
        List<String> failures = new ArrayList<>();
        List<Integer> codes = want.statusCodes() == null ? List.of() : want.statusCodes();
        if (codes.isEmpty() && status >= 400) {
            failures.add("status code " + status);
        } else if (!codes.isEmpty() && !codes.contains(status)) {
            failures.add("status code " + status + " not in expected set "
                    + codes.stream().map(String::valueOf).collect(Collectors.joining(" ", "[", "]")));
        }
        if (!want.bodyContains().isEmpty() && !Utf8.contains(body, want.bodyContains())) {
            failures.add("body does not contain " + Quoting.quote(want.bodyContains()));
        }
        if (!want.bodyRegex().isEmpty()) {
            try {
                if (!QueryRegex.compile(want.bodyRegex()).find(new String(body, StandardCharsets.UTF_8))) {
                    failures.add("body does not match regex " + Quoting.quote(want.bodyRegex()));
                }
            } catch (QueryRegex.SyntaxException e) {
                failures.add("invalid body regex: " + e.getMessage());
            }
        }
        if (want.maxResponseTimeMs() > 0 && latencyMs > want.maxResponseTimeMs()) {
            failures.add("response time " + new BigDecimal(latencyMs).setScale(0, RoundingMode.HALF_EVEN)
                    + "ms exceeds " + want.maxResponseTimeMs() + "ms");
        }
        if (want.tlsMinDaysRemaining() > 0) {
            if (tlsDays < 0) {
                failures.add("TLS expiry assertion set but the connection was not TLS");
            } else if (tlsDays < want.tlsMinDaysRemaining()) {
                failures.add("TLS certificate expires in " + tlsDays + " days (minimum " + want.tlsMinDaysRemaining() + ")");
            }
        }
        return failures;
    }
}
