package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.json.GoStruct;
import com.tracewayapp.traceway.json.GoStruct.Kind;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.services.email.EmailService;
import java.util.Map;
import org.springframework.stereotype.Service;

/** Makes the adapter of a channel or contact method from its stored config. */
@Service
public class Adapters {
    private static final Map<String, GoStruct> CONFIGS = Map.of(
            "email", struct("EmailAdapter").field("recipients", Kind.STRINGS),
            "webhook", struct("WebhookAdapter").field("url", Kind.STRING).field("method", Kind.STRING)
                    .field("headers", Kind.STRING_MAP).field("secret", Kind.STRING),
            "slack", struct("SlackAdapter").field("webhookUrl", Kind.STRING).field("channel", Kind.STRING)
                    .field("username", Kind.STRING),
            "github", struct("GitHubAdapter").field("token", Kind.STRING).field("owner", Kind.STRING)
                    .field("repo", Kind.STRING).field("labels", Kind.STRINGS),
            "pushover", struct("PushoverAdapter").field("userKey", Kind.STRING).field("appToken", Kind.STRING)
                    .field("device", Kind.STRING).field("priority", Kind.INT).field("retry", Kind.INT)
                    .field("expire", Kind.INT).field("sound", Kind.STRING).field("ttl", Kind.INT)
                    .field("html", Kind.BOOL).field("callback", Kind.STRING),
            "telegram", struct("TelegramAdapter").field("botToken", Kind.STRING).field("chatId", Kind.STRING),
            "sms", struct("SmsAdapter").field("phoneNumber", Kind.STRING));

    private final Config config;
    private final EmailService emailService;

    Adapters(Config config, EmailService emailService) {
        this.config = config;
        this.emailService = emailService;
    }

    private static GoStruct struct(String name) {
        return new GoStruct("notifications", name);
    }

    /** The way out that the config of a channel or contact method describes. */
    public Adapter create(String channelType, RawJson config) throws Adapter.InvalidException {
        GoStruct struct = CONFIGS.get(channelType);
        if (struct == null) {
            throw new Adapter.InvalidException("unknown channel type: " + channelType);
        }
        GoStruct.Values v;
        try {
            v = struct.decode(config);
        } catch (GoStruct.DecodeException e) {
            throw new Adapter.InvalidException("invalid " + channelType + " config: " + e.getMessage());
        }
        return switch (channelType) {
            case "email" -> new EmailAdapter(emailService, v.texts("recipients"));
            case "webhook" -> new WebhookAdapter(v.text("url"), v.text("method"), v.map("headers"), v.text("secret"));
            case "slack" -> new SlackAdapter(v.text("webhookUrl"), v.text("channel"), v.text("username"));
            case "github" -> new GitHubAdapter(v.text("token"), v.text("owner"), v.text("repo"), v.texts("labels"));
            case "pushover" -> new PushoverAdapter(v);
            case "telegram" -> new TelegramAdapter(v.text("botToken"), v.text("chatId"));
            default -> new SmsAdapter(this.config, v.text("phoneNumber"));
        };
    }

    /** What is wrong with a config, or null when a channel can be saved with it. */
    public String problem(String channelType, RawJson config) {
        try {
            create(channelType, config).validate();
            return null;
        } catch (Adapter.InvalidException e) {
            return e.getMessage();
        }
    }

    /** Sends a test message now; the message to show when it could not be delivered, or null. */
    public String test(String channelType, RawJson config, NotificationMessage message) {
        Adapter adapter;
        try {
            adapter = create(channelType, config);
        } catch (Adapter.InvalidException e) {
            return e.getMessage();
        }
        try {
            adapter.send(message);
            return null;
        } catch (Exception e) {
            return "Test notification failed: " + Dispatch.message(e);
        }
    }
}
