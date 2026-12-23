package com.tracewayapp.traceway.alerting;

import static com.tracewayapp.traceway.util.GoFormat.truncateRunes;

import com.fasterxml.jackson.databind.JsonNode;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.net.NetException;
import com.tracewayapp.traceway.outbox.PermanentException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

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
                            "Accept", "application/vnd.github+json"), GoJson.encode(payload(msg)));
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
            parsed = GoJson.tree(body);
        } catch (IOException e) {
            return "";
        }
        if (parsed == null || parsed.path("message").asText().isEmpty()) {
            return "";
        }
        List<String> reasons = new ArrayList<>();
        for (JsonNode e : parsed.path("errors")) {
            String reason = (e.path("field").asText() + " " + e.path("code").asText() + " " + e.path("message").asText()).strip();
            if (!reason.isEmpty()) {
                reasons.add(reason);
            }
        }
        String detail = ": " + parsed.path("message").asText();
        return truncateRunes(reasons.isEmpty() ? detail : detail + " (" + String.join("; ", reasons) + ")", 500);
    }
}
