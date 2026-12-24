package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.NotificationEmail.EmailAlert;
import com.tracewayapp.traceway.alerting.NotificationEmail.EmailCheck;
import com.tracewayapp.traceway.alerting.NotificationEmail.EmailException;
import com.tracewayapp.traceway.alerting.NotificationEmail.EmailField;
import com.tracewayapp.traceway.alerting.NotificationEmail.EmailFlagged;
import com.tracewayapp.traceway.alerting.NotificationEmail.EmailPage;
import com.tracewayapp.traceway.alerting.NotificationEmail.EmailTest;
import com.tracewayapp.traceway.email.EmailService.Email;
import com.tracewayapp.traceway.email.EmailService;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.util.GoQuote;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** {@code email_preview.controller.go}: every email with sample data. Only routed with {@code EMAIL_PREVIEW_ENABLED}. */
@Singleton
final class EmailPreviewController {
    private static final String SITE = "https://traceway.example.com";

    private final EmailService emailService;

    @Inject
    EmailPreviewController(EmailService emailService) {
        this.emailService = emailService;
    }

    private static Email email(String template, String subject, String title, String badge, String color, String url,
                               String footer, Object data) {
        return new Email(List.of(), subject, "", template, data, "", title, badge, color, url, footer, "");
    }

    private static String fired(String rule) {
        return "You are receiving this because the notification rule \"" + rule + "\" fired.";
    }

    private static Email exception(String template, String title) {
        String trace = """
                runtime error: invalid memory address or nil pointer dereference
                \tgithub.com/acme/api/handlers.(*UserHandler).Get
                \t\t/app/handlers/user.go:142
                \tgithub.com/acme/api/store.(*Users).ByID
                \t\t/app/store/users.go:88""";
        return email(template, "[CRITICAL] " + title, title, "CRITICAL", EmailService.COLOR_CRITICAL,
                SITE + "/issues/9c7bc73da37328f2", fired("Critical errors"),
                NotificationEmail.of(template, new EmailException("Acme Production", "*fmt.wrapError",
                        "01930f8c-2b1a-7f3e-9c4d-5a6b7c8d9e0f", "9c7bc73da37328f2", "2026-08-24 09:41:12 UTC", "1.9.19",
                        "api-blue-3", "Endpoint", "GET /api/users/:id",
                        List.of(new EmailField("tenant", "acme-prod"), new EmailField("user_id", "8412")), trace)));
    }

    private static Map<String, Email> previews() {
        Map<String, Email> all = new TreeMap<>();
        all.put("invitation", email("invitation", "You've been invited to join Acme Inc on Traceway",
                "Join Acme Inc on Traceway", "", "", SITE + "/accept-invitation?token=sample",
                "This invitation expires in 7 days. If you did not expect it, you can safely ignore this email.",
                Map.of("InviterName", "Dana Whitfield", "OrgName", "Acme Inc")));
        all.put("password_reset", email("password_reset", "Reset your Traceway password", "Reset your password", "", "",
                SITE + "/reset-password?token=sample", "This link expires in 1 hour. If you did not ask for a reset, you can"
                        + " safely ignore this email and your password stays unchanged.", null));
        all.put("new_error", exception("new_error", "[Acme Production] New error: *fmt.wrapError"));
        all.put("error_regression",
                exception("error_regression", "[Acme Production] Resolved error reappeared: *fmt.wrapError"));
        String down = "[Acme Production] Check \"Checkout API\" is down";
        all.put("check_down", email("check_down", "[CRITICAL] " + down, down, "CRITICAL", EmailService.COLOR_CRITICAL,
                SITE + "/monitors/7", fired("Monitor alerts"), NotificationEmail.of("check_down",
                        new EmailCheck("Acme Production", "Checkout API", 3, "dial tcp 10.0.0.4:443: i/o timeout"))));
        String recovered = "[Acme Production] Check \"Checkout API\" recovered";
        all.put("check_recovered", email("check_recovered", "[INFO] " + recovered, recovered, "INFO", EmailService.COLOR_INFO,
                SITE + "/monitors/7", fired("Monitor alerts"),
                NotificationEmail.of("check_recovered", new EmailCheck("Acme Production", "Checkout API", 0, ""))));
        String slow = "[Acme Production] P95 latency 2480ms on GET /api/users/:id";
        all.put("alert", email("alert", "[WARNING] " + slow, slow, "WARNING", EmailService.COLOR_WARNING, SITE + "/endpoints",
                fired("Latency watch"), NotificationEmail.of(new EmailAlert("Acme Production", "The P95 latency for GET"
                        + " /api/users/:id has reached 2480ms over the last 15 minutes (threshold: 800ms).", "Endpoint",
                        "GET /api/users/:id", "P95 2480ms", "800ms", 15))));
        String flagged = "[Acme Production] AI conversation flagged: password, ssn";
        all.put("ai_flagged", email("ai_flagged", "[WARNING] " + flagged, flagged, "WARNING", EmailService.COLOR_WARNING,
                SITE + "/ai-traces/conversations", fired("AI content review"), NotificationEmail.of(
                        new EmailFlagged("Acme Production", "conv_7f21ac", "8412", List.of("password", "ssn")))));
        String page = "[Page] [Acme Production] New error: *fmt.wrapError";
        String body = """
                A new error has been detected: *fmt.wrapError

                Exception ID: 01930f8c-2b1a-7f3e-9c4d-5a6b7c8d9e0f
                Hash: 9c7bc73da37328f2
                Endpoint: GET /api/users/:id

                Stack trace:
                runtime error: invalid memory address or nil pointer dereference
                \tgithub.com/acme/api/handlers.(*UserHandler).Get
                \t\t/app/handlers/user.go:142""";
        all.put("page", email("page", "[CRITICAL] " + page, page, "CRITICAL", EmailService.COLOR_CRITICAL,
                SITE + "/ack/twk_sample", "", NotificationEmail.of(new EmailPage(body, "Critical errors", 4, 0))));
        String test = "Traceway Test Notification";
        all.put("test", email("test", "[INFO] " + test, test, "INFO", EmailService.COLOR_INFO, "", "",
                NotificationEmail.of(new EmailTest("notification channel"))));
        return all;
    }

    static void index(Ctx c) {
        StringBuilder page = new StringBuilder("<!DOCTYPE html><html><head><meta charset=\"utf-8\">"
                + "<title>Traceway email previews</title><style>body{font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',"
                + "Helvetica,Arial,sans-serif;background:#f6f8fa;color:#1f2328;padding:32px}"
                + "a{color:#0969da;text-decoration:none}li{margin:8px 0}code{color:#59636e}</style></head><body>"
                + "<h1>Email previews</h1><ul>");
        previews().forEach((name, email) -> page.append("<li><a href=\"/api/email-preview/").append(name).append("\">")
                .append(name).append("</a> <code>").append(escape(email.subject())).append("</code></li>"));
        c.data(200, "text/html; charset=utf-8", page.append("</ul></body></html>").toString().getBytes(StandardCharsets.UTF_8));
    }

    /** {@code html.EscapeString}. */
    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("'", "&#39;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&#34;");
    }

    void show(Ctx c) {
        String name = c.param("template");
        Email email = previews().get(name);
        if (email == null) {
            c.string(404, "no email template named " + GoQuote.quote(name));
        } else if (c.query("format").equals("text")) {
            c.data(200, "text/plain; charset=utf-8",
                    ("Subject: " + email.subject() + "\n\n" + email.text()).getBytes(StandardCharsets.UTF_8));
        } else {
            c.data(200, "text/html; charset=utf-8", emailService.render(email).getBytes(StandardCharsets.UTF_8));
        }
    }
}
