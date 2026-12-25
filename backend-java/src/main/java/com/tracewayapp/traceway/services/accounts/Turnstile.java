package com.tracewayapp.traceway.services.accounts;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.net.CallContext;
import com.tracewayapp.traceway.net.HttpClient;
import com.tracewayapp.traceway.util.UrlText;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;

/** Cloudflare's captcha, which registration asks for when {@code TURNSTILE_SECRET_KEY} is set. */
@Service
class Turnstile {
    private static final String VERIFY = "https://challenges.cloudflare.com/turnstile/v0/siteverify";
    private static final HttpClient CLIENT = new HttpClient(HttpClient.Options.DEFAULT);
    private static final int MAX_VERDICT = 1 << 20;
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final String secret;

    Turnstile(Config config) {
        this.secret = config.security().turnstileSecret();
    }

    /** @param answer what the page got for solving the captcha */
    void requireHuman(String answer, String address) {
        if (secret.isEmpty()) {
            return;
        }
        if (answer.isEmpty()) {
            throw ApiException.badRequest("captcha verification required");
        }
        if (!verify(answer, address)) {
            throw ApiException.badRequest("captcha verification failed");
        }
    }

    private boolean verify(String answer, String address) {
        String form = "remoteip=" + UrlText.queryEscape(address) + "&response=" + UrlText.queryEscape(answer)
                + "&secret=" + UrlText.queryEscape(secret);
        try (CallContext ctx = CallContext.withTimeout(TIMEOUT)) {
            HttpClient.Request request = HttpClient.Request.of("POST", VERIFY, form.getBytes(StandardCharsets.UTF_8));
            request.headers().set("Content-Type", "application/x-www-form-urlencoded");
            try (HttpClient.Response response = CLIENT.send(ctx, request)) {
                return Json.tree(response.body().readNBytes(MAX_VERDICT)).path("success").asBoolean(false);
            }
        } catch (IOException | JacksonException e) {
            return false;
        }
    }
}
