package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.security.Anyone;
import com.tracewayapp.traceway.services.email.EmailPreviews;
import com.tracewayapp.traceway.services.email.EmailService;
import com.tracewayapp.traceway.services.email.EmailService.Email;
import com.tracewayapp.traceway.util.Quoting;
import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;

/** Shows every email with sample data. Unless {@code EMAIL_PREVIEW_ENABLED} is set, there are no such pages. */
@RestController
@RequestMapping("/api/email-preview")
@Anyone
class EmailPreviewController {
    private static final MediaType HTML = new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8);
    private static final MediaType TEXT = new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8);
    private static final String INDEX = """
            <!DOCTYPE html><html><head><meta charset="utf-8"><title>Traceway email previews</title><style>\
            body{font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Helvetica,Arial,sans-serif;background:#f6f8fa;\
            color:#1f2328;padding:32px}a{color:#0969da;text-decoration:none}li{margin:8px 0}code{color:#59636e}</style></head>\
            <body><h1>Email previews</h1><ul>%s</ul></body></html>""";
    private static final String INDEX_ENTRY = "<li><a href=\"/api/email-preview/%s\">%1$s</a> <code>%s</code></li>";

    private final EmailService emailService;
    private final boolean enabled;

    EmailPreviewController(EmailService emailService, Config config) {
        this.emailService = emailService;
        this.enabled = config.server().emailPreview();
    }

    @GetMapping
    ResponseEntity<byte[]> index() {
        requireEnabled();
        StringBuilder entries = new StringBuilder();
        EmailPreviews.all().forEach((template, email) ->
                entries.append(INDEX_ENTRY.formatted(template, HtmlUtils.htmlEscape(email.subject()))));
        return page(HttpStatus.OK, HTML, INDEX.formatted(entries));
    }

    @GetMapping("/{template}")
    ResponseEntity<byte[]> show(@PathVariable String template, @RequestParam(defaultValue = "") String format) {
        requireEnabled();
        Email email = EmailPreviews.all().get(template);
        if (email == null) {
            return page(HttpStatus.NOT_FOUND, TEXT, "no email template named " + Quoting.quote(template));
        }
        return format.equals("text") ? page(HttpStatus.OK, TEXT, "Subject: " + email.subject() + "\n\n" + email.text())
                : page(HttpStatus.OK, HTML, emailService.render(email));
    }

    private void requireEnabled() {
        if (!enabled) {
            throw ApiException.notFound("Not found");
        }
    }

    private static ResponseEntity<byte[]> page(HttpStatus status, MediaType type, String content) {
        return ResponseEntity.status(status).contentType(type).body(content.getBytes(StandardCharsets.UTF_8));
    }
}
