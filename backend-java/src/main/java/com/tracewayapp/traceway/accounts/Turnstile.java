package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.http.GoUrl;
import com.tracewayapp.traceway.json.GoJson;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** {@code services.TurnstileService}: Cloudflare Turnstile on registration when TURNSTILE_SECRET_KEY is set. */
final class Turnstile {
    private Turnstile() {}

    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    /** Null when the captcha passes or Turnstile is off, else the error message. */
    static String verify(Config cfg, String token, String remoteIp) {
        if (cfg.turnstileSecretKey.isEmpty()) {
            return null;
        }
        if (token.isEmpty()) {
            return "captcha verification required";
        }
        String form = "remoteip=" + GoUrl.queryEscape(remoteIp) + "&response=" + GoUrl.queryEscape(token)
                + "&secret=" + GoUrl.queryEscape(cfg.turnstileSecretKey);
        try {
            HttpResponse<byte[]> r = CLIENT.send(HttpRequest.newBuilder(URI.create("https://challenges.cloudflare.com/turnstile/v0/siteverify"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofByteArray());
            return GoJson.tree(r.body()).path("success").asBoolean(false) ? null : "captcha verification failed";
        } catch (Exception e) {
            return "captcha verification failed";
        }
    }
}
