package com.tracewayapp.traceway.runner;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.net.CallContext;
import com.tracewayapp.traceway.net.HttpClient;
import com.tracewayapp.traceway.security.RunnerSecret;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import tools.jackson.core.JacksonException;

/** The two requests a runner sends to its server. */
final class RunnerClient {
    /** Longer than the server holds a poll that has nothing to hand out. */
    static final Duration POLL_TIMEOUT = Duration.ofSeconds(40);
    static final Duration RESULT_TIMEOUT = Duration.ofSeconds(30);

    record Job(int runId, int checkId, int timeoutSeconds, String script, Map<String, String> env) {}

    private record Jobs(List<Job> jobs) {}

    record Result(String status, double latencyMs, @OmitEmpty String errorMessage, @OmitEmpty String screenshotBase64,
                  @OmitEmpty String outputTail) {}

    /** The server does not accept the secret, so trying again is pointless. */
    static final class RejectedException extends IOException {
        RejectedException(String answer) {
            super("the runner secret was rejected: " + answer);
        }
    }

    private final RunnerConfig config;
    private final HttpClient http = new HttpClient(HttpClient.Options.DEFAULT);

    RunnerClient(RunnerConfig config) {
        this.config = config;
    }

    List<Job> poll(CallContext ctx) throws IOException {
        try (HttpClient.Response response = post(ctx, "/api/runners/poll", Map.of("maxJobs", config.workers()))) {
            if (response.status() == 401) {
                throw new RejectedException(text(response));
            }
            if (response.status() != 200) {
                throw new IOException("poll returned " + response.status() + ": " + text(response));
            }
            List<Job> jobs = Json.decode(response.body().readAllBytes(), Jobs.class).jobs();
            return jobs == null ? List.of() : jobs;
        } catch (JacksonException e) {
            throw new IOException("poll returned something else than jobs", e);
        }
    }

    void report(CallContext ctx, int runId, Result result) throws IOException {
        try (HttpClient.Response response = post(ctx, "/api/runners/results/" + runId, result)) {
            response.body().readNBytes(4096);
            if (response.status() != 200) {
                throw new IOException("result returned " + response.status());
            }
        }
    }

    private HttpClient.Response post(CallContext ctx, String path, Object body) throws IOException {
        HttpClient.Request request = HttpClient.Request.of("POST", config.baseUrl() + path, Json.encode(body));
        request.headers().set("Authorization", "Bearer " + config.secret());
        request.headers().set("Content-Type", "application/json");
        request.headers().set(RunnerSecret.VERSION_HEADER, Runner.VERSION);
        request.headers().set(RunnerSecret.NAME_HEADER, config.name());
        return http.send(ctx, request);
    }

    private static String text(HttpClient.Response response) throws IOException {
        return new String(response.body().readNBytes(1024), StandardCharsets.UTF_8).strip();
    }
}
