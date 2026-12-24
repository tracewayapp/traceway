package com.tracewayapp.traceway.alerting;

import com.fasterxml.jackson.databind.JsonNode;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.http.GoUrl;
import com.tracewayapp.traceway.json.GoJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Delivers through the Twilio Messages API. Without Twilio credentials SMS is not offered at all, so {@link #send} only
 * has to fail loudly for deliveries queued before the credentials were removed.
 */
public final class SmsAdapter implements Adapter {
    private static final Pattern E164 = Pattern.compile("\\+[1-9][0-9]{1,14}");
    private static final int SUBJECT_LIMIT = 110;

    private final Config config;
    private final String phoneNumber;

    SmsAdapter(Config config, String phoneNumber) {
        this.config = config;
        this.phoneNumber = phoneNumber;
    }

    @Override
    public String type() {
        return "sms";
    }

    @Override
    public void validate() throws InvalidException {
        if (!E164.matcher(phoneNumber).matches()) {
            throw new InvalidException("The phone number must be in international E.164 format (e.g. +12025550123).");
        }
    }

    @Override
    public void send(NotificationMessage msg) throws Exception {
        Config cfg = config;
        if (!cfg.twilioEnabled()) {
            // Success here would mark the row sent for a phone that got nothing. The number is masked: errors reach logs.
            throw new Exception("sms delivery to " + mask(phoneNumber) + " is not configured: no Twilio credentials");
        }
        Map<String, List<String>> form = new TreeMap<>(Map.of("To", List.of(phoneNumber), "Body", List.of(text(msg))));
        if (!cfg.twilioMessagingServiceSID.isEmpty()) {
            form.put("MessagingServiceSid", List.of(cfg.twilioMessagingServiceSID));
        } else {
            form.put("From", List.of(cfg.twilioFromNumber));
        }
        String basic = Base64.getEncoder().encodeToString(
                (cfg.twilioAccountSID + ":" + cfg.twilioAuthToken).getBytes(StandardCharsets.UTF_8));
        Outbound.Response r;
        try {
            r = Outbound.post("https://api.twilio.com/2010-04-01/Accounts/" + TelegramAdapter.pathEscape(cfg.twilioAccountSID)
                            + "/Messages.json",
                    Map.of("Authorization", "Basic " + basic, "Content-Type", "application/x-www-form-urlencoded"),
                    GoUrl.encodeQuery(form).getBytes(StandardCharsets.UTF_8));
        } catch (Outbound.FailedException e) {
            throw new Exception("twilio request failed: " + e.full);
        }
        if (r.status() == 200 || r.status() == 201) {
            return;
        }
        JsonNode body = null;
        try {
            body = GoJson.tree(r.body());
        } catch (IOException e) {
            // Reported by status below.
        }
        if (body != null && !body.path("message").asText().isEmpty()) {
            throw new Exception("twilio returned " + r.status() + " (code " + body.path("code").asInt() + "): "
                    + body.path("message").asText().replace(phoneNumber, mask(phoneNumber)));
        }
        throw new Exception("twilio returned " + r.status());
    }

    /** {@code MaskPhoneNumber}: only the last 4 digits, for logs, errors and delivery records. */
    public static String mask(String number) {
        byte[] b = number.getBytes(StandardCharsets.UTF_8);
        return b.length <= 4 ? "***" : "***" + new String(b, b.length - 4, 4, StandardCharsets.UTF_8);
    }

    /** Severity tag, shortened subject and the ack link: roughly two GSM segments. */
    static String text(NotificationMessage msg) {
        String tag = switch (msg.severity()) {
            case NotificationMessage.CRITICAL -> "[Traceway CRITICAL]";
            case NotificationMessage.WARNING -> "[Traceway WARNING]";
            default -> "[Traceway]";
        };
        String subject = msg.subject();
        byte[] b = subject.getBytes(StandardCharsets.UTF_8);
        if (b.length > SUBJECT_LIMIT) {
            int cut = SUBJECT_LIMIT - 1;
            while (cut > 0 && (b[cut] & 0xc0) == 0x80) {
                cut--;
            }
            subject = new String(b, 0, cut, StandardCharsets.UTF_8) + "…";
        }
        String text = tag + " " + subject;
        return msg.url().isEmpty() ? text : text + " Ack: " + msg.url();
    }
}
