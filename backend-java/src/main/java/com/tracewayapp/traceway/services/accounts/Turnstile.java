package com.tracewayapp.traceway.services.accounts;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.util.UrlText;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;

/** Cloudflare's captcha, which registration asks for when {@code TURNSTILE_SECRET_KEY} is set. */
@Service
class Turnstile {
    private static final URI VERIFY = URI.create("https://challenges.cloudflare.com/turnstile/v0/siteverify");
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
        HttpRequest request = HttpRequest.newBuilder(VERIFY).timeout(TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build()) {
            byte[] verdict = client.send(request, HttpResponse.BodyHandlers.ofByteArray()).body();
            return Json.tree(verdict).path("success").asBoolean(false);
        } catch (IOException | JacksonException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
