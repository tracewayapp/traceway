package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.net.NetException;
import com.tracewayapp.traceway.services.outbox.PermanentException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

record SlackAdapter(String webhookUrl, String channel, String username) implements Adapter {
    private static final Pattern ERROR_CODE = Pattern.compile("[a-z_]{1,100}");

    @Override
    public String type() {
        return "slack";
    }

    @Override
    public void validate() throws InvalidException {
        if (webhookUrl.isEmpty()) {
            throw new InvalidException("Slack webhook URL is required");
        }
    }

    Map<String, Object> payload(NotificationMessage msg) {
        String color = switch (msg.severity()) {
            case NotificationMessage.WARNING -> "#FF9800";
            case NotificationMessage.CRITICAL -> "#F44336";
            default -> "#2196F3";
        };
        Map<String, Object> attachment = new TreeMap<>(Map.of("color", msg.recovered() ? "#4CAF50" : color,
                "title", msg.subject(), "text", msg.body(), "footer", "Traceway Alerts", "ts", Instant.now().getEpochSecond()));
        if (Messages.isAbsoluteUrl(msg.url())) {
            attachment.put("title_link", msg.url());
        }
        Map<String, Object> payload = new TreeMap<>(Map.of("username", username.isEmpty() ? "Traceway" : username,
                "attachments", List.of(attachment)));
        if (!channel.isEmpty()) {
            payload.put("channel", channel);
        }
        return payload;
    }

    @Override
    public void send(NotificationMessage msg) throws Exception {
        Outbound.Response r;
        try {
            r = Outbound.post(webhookUrl, Map.of("Content-Type", "application/json"), Json.encode(payload(msg)));
        } catch (NetException e) {
            throw new Exception("failed to create Slack request: " + e.getMessage());
        } catch (Outbound.FailedException e) {
            // The webhook URL is the credential, so the error may not repeat it.
            throw new Exception("Slack request failed: " + e.getMessage());
        }
        if (r.status() == 200) {
            return;
        }
        String reason = new String(r.body(), StandardCharsets.UTF_8).strip();
        String error = "Slack returned status " + r.status() + (ERROR_CODE.matcher(reason).matches() ? ": " + reason : "");
        switch (r.status()) {
            // A revoked webhook, an archived channel or a refused payload is answered the same way on every retry.
            case 400, 403, 404, 410 -> throw new PermanentException(error);
            default -> throw new Exception(error);
        }
    }
}
