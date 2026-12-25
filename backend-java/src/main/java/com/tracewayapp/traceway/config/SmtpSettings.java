package com.tracewayapp.traceway.config;

/**
 * The mail server.
 *
 * @param enabled  whether emails are sent, else they are written to the log
 * @param username {@code ""} for a server without a login
 */
public record SmtpSettings(boolean enabled, String host, int port, String username, String password, String from) {
    static SmtpSettings of(Variables env) {
        return new SmtpSettings(env.isTrue("SMTP_ENABLED"), env.text("SMTP_HOST"), env.number("SMTP_PORT", 1, 587),
                env.text("SMTP_USERNAME"), env.text("SMTP_PASSWORD"), env.text("SMTP_FROM"));
    }
}
