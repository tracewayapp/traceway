package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.json.GoStruct;
import com.tracewayapp.traceway.json.GoStruct.Kind;
import com.tracewayapp.traceway.json.RawJson;
import java.util.Map;

/** {@code notifications.Adapter}: one configured way out (email, Slack, a webhook, a phone...). */
public interface Adapter {
    /** The config is missing something or malformed; the message is shown in the form. */
    final class InvalidException extends Exception {
        public InvalidException(String message) {
            super(message);
        }
    }

    String type();

    void validate() throws InvalidException;

    /** Delivers or throws; a {@code PermanentException} says that a retry would fail the same way. */
    void send(NotificationMessage msg) throws Exception;

    /** {@code notifications.NewAdapter}: decodes the config of a channel or contact method. */
    static Adapter create(String channelType, RawJson config) throws InvalidException {
        GoStruct struct = Structs.BY_TYPE.get(channelType);
        if (struct == null) {
            throw new InvalidException("unknown channel type: " + channelType);
        }
        GoStruct.Values v;
        try {
            v = struct.decode(config);
        } catch (GoStruct.DecodeException e) {
            throw new InvalidException("invalid " + channelType + " config: " + e.getMessage());
        }
        return switch (channelType) {
            case "email" -> new EmailAdapter(v.texts("recipients"));
            case "webhook" -> new WebhookAdapter(v.text("url"), v.text("method"), v.map("headers"), v.text("secret"));
            case "slack" -> new SlackAdapter(v.text("webhookUrl"), v.text("channel"), v.text("username"));
            case "github" -> new GitHubAdapter(v.text("token"), v.text("owner"), v.text("repo"), v.texts("labels"));
            case "pushover" -> new PushoverAdapter(v);
            case "telegram" -> new TelegramAdapter(v.text("botToken"), v.text("chatId"));
            default -> new SmsAdapter(v.text("phoneNumber"));
        };
    }

    /** What is wrong with a config, or null when a channel can be saved with it. */
    static String problem(String channelType, RawJson config) {
        try {
            create(channelType, config).validate();
            return null;
        } catch (InvalidException e) {
            return e.getMessage();
        }
    }

    /** Sends a test message now; the message to show when it could not be delivered, or null. */
    static String test(String channelType, RawJson config, NotificationMessage message) {
        Adapter adapter;
        try {
            adapter = create(channelType, config);
        } catch (InvalidException e) {
            return e.getMessage();
        }
        try {
            adapter.send(message);
            return null;
        } catch (Exception e) {
            return "Test notification failed: " + Dispatch.message(e);
        }
    }

    final class Structs {
        private Structs() {}

        private static GoStruct of(String name) {
            return new GoStruct("notifications", name);
        }

        static final Map<String, GoStruct> BY_TYPE = Map.of(
                "email", of("EmailAdapter").field("recipients", Kind.STRINGS),
                "webhook", of("WebhookAdapter").field("url", Kind.STRING).field("method", Kind.STRING)
                        .field("headers", Kind.STRING_MAP).field("secret", Kind.STRING),
                "slack", of("SlackAdapter").field("webhookUrl", Kind.STRING).field("channel", Kind.STRING)
                        .field("username", Kind.STRING),
                "github", of("GitHubAdapter").field("token", Kind.STRING).field("owner", Kind.STRING)
                        .field("repo", Kind.STRING).field("labels", Kind.STRINGS),
                "pushover", of("PushoverAdapter").field("userKey", Kind.STRING).field("appToken", Kind.STRING)
                        .field("device", Kind.STRING).field("priority", Kind.INT).field("retry", Kind.INT)
                        .field("expire", Kind.INT).field("sound", Kind.STRING).field("ttl", Kind.INT)
                        .field("html", Kind.BOOL).field("callback", Kind.STRING),
                "telegram", of("TelegramAdapter").field("botToken", Kind.STRING).field("chatId", Kind.STRING),
                "sms", of("SmsAdapter").field("phoneNumber", Kind.STRING));
    }
}
