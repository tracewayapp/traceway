package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.email.EmailService;
import com.tracewayapp.traceway.email.MailAddress;
import com.tracewayapp.traceway.util.GoQuote;
import java.util.List;

final class EmailAdapter implements Adapter {
    private final EmailService emailService;
    private final List<String> recipients;

    EmailAdapter(EmailService emailService, List<String> recipients) {
        this.emailService = emailService;
        this.recipients = recipients;
    }

    @Override
    public String type() {
        return "email";
    }

    @Override
    public void validate() throws InvalidException {
        if (recipients.isEmpty()) {
            throw new InvalidException("at least one recipient is required");
        }
        if (recipients.size() > 10) {
            throw new InvalidException("maximum 10 recipients allowed");
        }
        for (String r : recipients) {
            if (MailAddress.parse(r) == null || r.contains("\r") || r.contains("\n")) {
                throw new InvalidException("invalid email address: " + r);
            }
        }
    }

    @Override
    public void send(NotificationMessage msg) throws Exception {
        emailService.send(email(msg, recipients));
    }

    /** {@code services.NotificationEmail}: severity chip, absolute link and the "why you got this" footer. */
    EmailService.Email email(NotificationMessage msg, List<String> recipients) {
        NotificationEmail payload = msg.email() != null ? msg.email()
                : NotificationEmail.of(new NotificationEmail.EmailAlert("", msg.body(), "", "", "", "", 0));
        String badge = "";
        String color = "";
        switch (msg.severity()) {
            case NotificationMessage.CRITICAL -> {
                badge = "CRITICAL";
                color = EmailService.COLOR_CRITICAL;
            }
            case NotificationMessage.WARNING -> {
                badge = "WARNING";
                color = EmailService.COLOR_WARNING;
            }
            case NotificationMessage.INFO -> {
                badge = "INFO";
                color = EmailService.COLOR_INFO;
            }
            default -> {
            }
        }
        String subject = badge.isEmpty() ? msg.subject() : "[" + badge + "] " + msg.subject();
        String url = msg.url().startsWith("/") ? emailService.baseUrl() + msg.url() : msg.url();
        String footer = msg.ruleType().equals("test") || msg.ruleName().isEmpty() ? ""
                : "You are receiving this because the notification rule " + GoQuote.quote(msg.ruleName()) + " fired.";
        return new EmailService.Email(recipients, subject, plaintext(msg.body(), url, footer), payload.template(), payload,
                "", msg.subject(), badge, color, url, footer, "");
    }

    private static String plaintext(String body, String url, String footer) {
        int end = body.length();
        while (end > 0 && body.charAt(end - 1) == '\n') {
            end--;
        }
        String text = body.substring(0, end);
        if (!url.isEmpty() && !body.contains(url)) {
            text += "\n\n" + url;
        }
        return footer.isEmpty() ? text : text + "\n\n" + footer;
    }
}
