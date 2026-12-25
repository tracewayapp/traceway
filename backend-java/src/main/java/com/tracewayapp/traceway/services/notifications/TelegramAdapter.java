package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.net.NetException;
import com.tracewayapp.traceway.services.outbox.PermanentException;
import com.tracewayapp.traceway.util.UrlText;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import static com.tracewayapp.traceway.util.TextFormat.runeCount;
import static com.tracewayapp.traceway.util.TextFormat.truncateRunes;

record TelegramAdapter(String botToken, String chatId) implements Adapter {
    /** The Bot API's sendMessage limit; it refuses a longer message instead of cutting it. */
    static final int MAX_MESSAGE = 4096;
    static final String TRUNCATED = "\n\n[truncated]";
    private static final Pattern TOKEN = Pattern.compile("[0-9]+:[A-Za-z0-9_-]+");

    @Override
    public String type() {
        return "telegram";
    }

    @Override
    public void validate() throws InvalidException {
        String token = botToken.strip();
        if (token.isEmpty()) {
            throw new InvalidException("Telegram bot token is required");
        }
        if (!TOKEN.matcher(token).matches()) {
            throw new InvalidException("Telegram bot token format looks invalid (expected '<id>:<secret>')");
        }
        if (chatId.isBlank()) {
            throw new InvalidException("Telegram chat ID is required");
        }
    }

    @Override
    public void send(NotificationMessage msg) throws Exception {
        Map<String, List<String>> form = new TreeMap<>(Map.of("chat_id", List.of(chatId), "text", List.of(text(msg)),
                "disable_web_page_preview", List.of("true")));
        Outbound.Response r;
        try {
            r = Outbound.post("https://api.telegram.org/bot" + pathEscape(botToken.strip()) + "/sendMessage",
                    Map.of("Content-Type", "application/x-www-form-urlencoded"),
                    UrlText.encodeQuery(form).getBytes(StandardCharsets.UTF_8));
        } catch (NetException e) {
            throw new Exception("failed to create Telegram request: " + e.getMessage());
        } catch (Outbound.FailedException e) {
            // The bot token is in the path, so the error may not repeat the URL.
            throw new Exception("Telegram request failed: " + e.getMessage());
        }
        JsonNode body = null;
        try {
            body = Json.tree(r.body());
        } catch (JacksonException e) {
            // Reported by status below.
        }
        if (r.status() == 200) {
            if (body != null && body.path("ok").isBoolean() && body.path("ok").asBoolean()) {
                return;
            }
            throw new Exception("Telegram returned unexpected response: " + new String(r.body(), StandardCharsets.UTF_8));
        }
        String description = body == null ? "" : body.path("description").asString("");
        String error = description.isEmpty() ? "Telegram returned status " + r.status()
                : "Telegram returned " + r.status() + ": " + description;
        switch (r.status()) {
            // A revoked token, an unknown chat and a blocked bot fail the same way on every retry.
            case 400, 401, 403, 404 -> throw new PermanentException(error);
            default -> throw new Exception(error);
        }
    }

    /** Escapes a segment of a path; unlike in a query, a space becomes {@code %20}. */
    static String pathEscape(String s) {
        StringBuilder b = new StringBuilder();
        for (byte raw : s.getBytes(StandardCharsets.UTF_8)) {
            int c = raw & 0xff;
            if ((c < 0x80 && Character.isLetterOrDigit(c)) || "-_.~$&+=:@".indexOf(c) >= 0) {
                b.append((char) c);
            } else {
                b.append(String.format("%%%02X", c));
            }
        }
        return b.toString();
    }

    /** Cuts the body, never the link: past the cut it is the only way to the rest. */
    static String text(NotificationMessage msg) {
        String footer = msg.url().isEmpty() ? "" : "\n\n" + msg.url();
        String head = msg.subject().isEmpty() ? msg.body() : msg.subject() + "\n\n" + msg.body();
        if (runeCount(head + footer) <= MAX_MESSAGE) {
            return head + footer;
        }
        return truncateRunes(head, MAX_MESSAGE - runeCount(footer) - runeCount(TRUNCATED)) + TRUNCATED + footer;
    }
}
