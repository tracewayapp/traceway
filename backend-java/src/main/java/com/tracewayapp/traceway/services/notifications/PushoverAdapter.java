package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.json.GoStruct;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.net.NetException;
import com.tracewayapp.traceway.services.outbox.PermanentException;
import com.tracewayapp.traceway.util.UrlText;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import static com.tracewayapp.traceway.util.TextFormat.runeCount;
import static com.tracewayapp.traceway.util.TextFormat.truncateRunes;

record PushoverAdapter(String userKey, String appToken, String device, int priority, int retry, int expire, String sound,
                       int ttl, boolean html, String callback) implements Adapter {
    static final int MAX_MESSAGE = 1024;
    static final int MAX_TITLE = 250;

    PushoverAdapter(GoStruct.Values v) {
        this(v.text("userKey"), v.text("appToken"), v.text("device"), v.number("priority"), v.number("retry"),
                v.number("expire"), v.text("sound"), v.number("ttl"), v.flag("html"), v.text("callback"));
    }

    @Override
    public String type() {
        return "pushover";
    }

    @Override
    public void validate() throws InvalidException {
        if (userKey.isEmpty()) {
            throw new InvalidException("Pushover user key is required");
        }
        if (appToken.isEmpty()) {
            throw new InvalidException("Pushover app token is required");
        }
        if (priority == 2) {
            if (retry < 30) {
                throw new InvalidException("Pushover retry must be at least 30 seconds");
            }
            if (expire < 1 || expire > 10800) {
                throw new InvalidException("Pushover expire must be between 1 and 10800 seconds");
            }
            if (retry >= expire) {
                throw new InvalidException("Pushover retry (" + retry + "s) must be less than expire (" + expire + "s)");
            }
        }
    }

    Map<String, List<String>> form(NotificationMessage msg) {
        Map<String, List<String>> form = new TreeMap<>();
        form.put("token", List.of(appToken));
        form.put("user", List.of(userKey));
        form.put("message", List.of(limit(msg.body(), MAX_MESSAGE)));
        if (!msg.subject().isEmpty()) {
            form.put("title", List.of(limit(msg.subject(), MAX_TITLE)));
        }
        if (!device.isEmpty()) {
            form.put("device", List.of(device));
        }
        if (!sound.isEmpty()) {
            form.put("sound", List.of(sound));
        }
        if (html) {
            form.put("html", List.of("1"));
        }
        if (ttl > 0) {
            form.put("ttl", List.of(Integer.toString(ttl)));
        }
        if (!msg.url().isEmpty()) {
            form.put("url", List.of(msg.url()));
        }
        form.put("timestamp", List.of(Long.toString(Instant.now().getEpochSecond())));
        // A recovery needs no acknowledgement, so it never repeats at emergency priority.
        int effective = msg.recovered() ? 0 : priority;
        form.put("priority", List.of(Integer.toString(effective)));
        if (effective == 2) {
            form.put("retry", List.of(Integer.toString(Math.max(retry, 30))));
            form.put("expire", List.of(Integer.toString(expire < 1 ? 3600 : Math.min(expire, 10800))));
            if (!callback.isEmpty()) {
                form.put("callback", List.of(callback));
            }
        }
        return form;
    }

    /** Pushover counts characters and rejects the whole message rather than cutting it. */
    static String limit(String s, int max) {
        return runeCount(s) <= max ? s : truncateRunes(s, max - 1) + "…";
    }

    @Override
    public void send(NotificationMessage msg) throws Exception {
        Outbound.Response r;
        try {
            r = Outbound.post("https://api.pushover.net/1/messages.json",
                    Map.of("Content-Type", "application/x-www-form-urlencoded", "User-Agent", "Traceway/1.0"),
                    UrlText.encodeQuery(form(msg)).getBytes(StandardCharsets.UTF_8));
        } catch (NetException e) {
            throw new Exception("failed to create Pushover request: " + e.getMessage());
        } catch (Outbound.FailedException e) {
            throw new Exception("Pushover request failed: " + e.full);
        }
        JsonNode body = null;
        try {
            body = Json.tree(r.body());
        } catch (JacksonException e) {
            // Reported by status below.
        }
        if (r.status() == 200) {
            if (body != null && body.path("status").isIntegralNumber() && body.path("status").asInt(0) == 1
                    && textOrAbsent(body.path("request"))) {
                return;
            }
            throw new Exception("Pushover returned unexpected response: " + new String(r.body(), StandardCharsets.UTF_8));
        }
        if (r.status() == 429) {
            throw new Exception("Pushover rate limit exceeded (monthly quota exhausted)");
        }
        String error = "Pushover returned status " + r.status();
        if (body != null && body.path("errors").isArray() && !body.path("errors").isEmpty()) {
            List<String> errors = new ArrayList<>();
            boolean texts = true;
            for (JsonNode e : body.path("errors")) {
                texts &= textOrAbsent(e);
                errors.add(e.isNull() ? "" : e.asString(""));
            }
            if (texts) {
                error = "Pushover returned " + r.status() + ": " + String.join("; ", errors);
            }
        }
        // An invalid app token or user key is refused the same way on every retry.
        if (r.status() == 400) {
            throw new PermanentException(error);
        }
        throw new Exception(error);
    }

    private static boolean textOrAbsent(JsonNode n) {
        return n.isString() || n.isNull() || n.isMissingNode();
    }
}
