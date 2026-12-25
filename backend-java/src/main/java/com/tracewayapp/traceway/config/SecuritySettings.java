package com.tracewayapp.traceway.config;

/**
 * Secrets, and who is let in.
 *
 * @param jwtSecret             signs the sessions of the dashboard
 * @param sessionSecret         seals the cookie of a sign-in with another service
 * @param passwordLogin         whether people may sign in with a password
 * @param turnstileSecret       checks the captcha of a registration, {@code ""} when there is none
 * @param healthToken           opens the detailed health report, {@code ""} when nobody may see it
 * @param privateAlertTargets   whether alerts may be sent to addresses of the server's own network
 */
public record SecuritySettings(String jwtSecret, String sessionSecret, boolean passwordLogin, String turnstileSecret,
        String healthToken, boolean privateAlertTargets) {
    static SecuritySettings of(Variables env) {
        String jwtSecret = env.text("JWT_SECRET");
        return new SecuritySettings(
                jwtSecret,
                env.text("OAUTH_SESSION_SECRET", jwtSecret),
                !env.isTrue("DISABLE_PASSWORD_LOGIN"),
                env.text("TURNSTILE_SECRET_KEY"),
                env.text("HEALTH_DEEP_TOKEN"),
                env.isTrue("ALLOW_PRIVATE_NOTIFICATION_TARGETS"));
    }
}
