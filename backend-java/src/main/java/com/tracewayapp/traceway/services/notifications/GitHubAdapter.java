package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.net.NetException;
import com.tracewayapp.traceway.services.outbox.PermanentException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import static com.tracewayapp.traceway.util.TextFormat.truncateRunes;

record GitHubAdapter(String token, String owner, String repo, List<String> labels) implements Adapter {
    // GitHub rejects a longer title or body with 422.
    static final int MAX_TITLE = 256;
    static final int MAX_BODY = 65536;

    @Override
    public String type() {
        return "github";
    }

    @Override
    public void validate() throws InvalidException {
        if (token.isEmpty()) {
            throw new InvalidException("GitHub token is required");
        }
        if (owner.isEmpty()) {
            throw new InvalidException("GitHub owner is required");
        }
        if (repo.isEmpty()) {
            throw new InvalidException("GitHub repo is required");
        }
    }

    Map<String, Object> payload(NotificationMessage msg) {
        String body = msg.body();
        if (Messages.isAbsoluteUrl(msg.url()) && !body.contains(msg.url())) {
            body += "\n\n[View in Traceway](" + msg.url() + ")";
        }
        Map<String, Object> payload = new TreeMap<>(Map.of("title", truncateRunes(msg.subject(), MAX_TITLE),
                "body", truncateRunes(body, MAX_BODY)));
        if (!labels.isEmpty()) {
            payload.put("labels", labels);
        }
        return payload;
    }

    @Override
    public void send(NotificationMessage msg) throws Exception {
        // Every send opens an issue, and an open issue saying the problem is over is noise nobody closes.
        if (msg.recovered()) {
            return;
        }
        Outbound.Response r;
        try {
            r = Outbound.post("https://api.github.com/repos/" + owner + "/" + repo + "/issues",
                    Map.of("Content-Type", "application/json", "Authorization", "Bearer " + token,
                            "Accept", "application/vnd.github+json"), Json.encode(payload(msg)));
        } catch (NetException e) {
            throw new Exception("failed to create GitHub request: " + e.getMessage());
        } catch (Outbound.FailedException e) {
            throw new Exception("GitHub request failed: " + e.full);
        }
        if (r.status() == 201) {
            return;
        }
        String error = "GitHub returned status " + r.status() + detail(r.body());
        switch (r.status()) {
            // A rejected token, a missing repository or an invalid issue fails on every retry; 403 and 429 are how GitHub
            // rate limits.
            case 400, 401, 404, 410, 422 -> throw new PermanentException(error);
            default -> throw new Exception(error);
        }
    }

    /** The reason GitHub gives, e.g. {@code : Validation Failed (title too_long)}. */
    static String detail(byte[] body) {
        JsonNode parsed;
        try {
            parsed = Json.tree(body);
        } catch (JacksonException e) {
            return "";
        }
        if (parsed == null || parsed.path("message").asString("").isEmpty()) {
            return "";
        }
        List<String> reasons = new ArrayList<>();
        for (JsonNode error : parsed.path("errors")) {
            String reason = Stream.of("field", "code", "message").map(part -> error.path(part).asString(""))
                    .collect(Collectors.joining(" ")).strip();
            if (!reason.isEmpty()) {
                reasons.add(reason);
            }
        }
        String detail = ": " + parsed.path("message").asString("");
        return truncateRunes(reasons.isEmpty() ? detail : detail + " (" + String.join("; ", reasons) + ")", 500);
    }
}
