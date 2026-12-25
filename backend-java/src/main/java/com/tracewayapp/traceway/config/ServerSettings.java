package com.tracewayapp.traceway.config;

import java.util.List;

/**
 * How the server is reached, and what it answers.
 *
 * @param baseUrl            {@code APP_BASE_URL}, where people open the dashboard, without a slash at its end; {@code ""} when unset
 * @param trustedProxies     the addresses and networks whose forwarding headers count
 * @param trustedProxyHeader a header that a platform's proxy always sets to the client's address
 * @param apiOnly            whether the dashboard is served by something else
 * @param maxReportBytes     what an upload of the SDKs may grow to
 * @param heartbeatSeconds   how often a client asks for its remote configuration
 * @param emailPreview       whether the emails can be looked at with sample data
 * @param bootstrapFile      creates the first organization, users and projects
 * @param monitoringUrl      where the server reports itself to, {@code <project token>@<url>}
 */
public record ServerSettings(List<String> ports, String baseUrl, List<String> trustedProxies, String trustedProxyHeader,
        boolean apiOnly, long maxReportBytes, int heartbeatSeconds, boolean emailPreview, String bootstrapFile, String monitoringUrl) {
    private static final String DEVELOPMENT_URL = "http://localhost:5173";
    private static final int DAY = 86_400;

    static ServerSettings of(Variables env) {
        return new ServerSettings(
                env.list("PORTS", "80,8082"),
                env.text("APP_BASE_URL").trim().replaceFirst("/+$", ""),
                trustedProxies(env),
                env.text("TRUSTED_PROXY_HEADER"),
                env.isTrue("API_ONLY"),
                env.megabytes("REPORT_MAX_BODY_MB", 64),
                Math.clamp(env.number("OPAMP_POLL_INTERVAL_SECONDS", Integer.MIN_VALUE, 300), 60, DAY),
                env.isTrue("EMAIL_PREVIEW_ENABLED"),
                env.text("BOOTSTRAP_FILE"),
                env.text("MONITORING_TRACEWAY_URL"));
    }

    private static List<String> trustedProxies(Variables env) {
        List<String> proxies = env.list("TRUSTED_PROXIES", "127.0.0.1,::1");
        return proxies.equals(List.of("*")) ? List.of("0.0.0.0/0", "::/0") : proxies;
    }

    /** For links that must work whatever is configured: {@link #baseUrl}, or the dashboard of a developer. */
    public String linkUrl() {
        return baseUrl.isEmpty() ? DEVELOPMENT_URL : baseUrl;
    }
}
