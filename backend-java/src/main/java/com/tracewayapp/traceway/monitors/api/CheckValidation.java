package com.tracewayapp.traceway.monitors.api;

import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.monitors.engine.HostHeader;
import com.tracewayapp.traceway.monitors.engine.SyntheticsSettings;
import com.tracewayapp.traceway.monitors.model.BrowserCheckConfig;
import com.tracewayapp.traceway.monitors.model.CheckType;
import com.tracewayapp.traceway.monitors.model.HttpCheckConfig;
import com.tracewayapp.traceway.monitors.model.SyntheticCheck;
import com.tracewayapp.traceway.monitors.model.TcpCheckConfig;
import com.tracewayapp.traceway.net.Url;
import com.tracewayapp.traceway.netguard.Netguard;
import com.tracewayapp.traceway.queries.text.GoRegex;
import com.tracewayapp.traceway.util.GoBytes;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** The rules a monitor has to meet before it is saved. */
final class CheckValidation {
    private static final Set<String> HTTP_METHODS = Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");
    private static final int MAX_SCRIPT_BYTES = 100 << 10;

    private final boolean allowPrivateTargets;

    CheckValidation(boolean allowPrivateTargets) {
        this.allowPrivateTargets = allowPrivateTargets;
    }

    /**
     * @param type     the check's type, which an update cannot change
     * @param config   the configuration to save
     * @param previous the saved check, or null for a new one
     */
    void validate(SyntheticCheckController.CheckRequest request, String type, RawJson config, SyntheticCheck previous) {
        if (request.name().isEmpty()) {
            throw HttpException.invalid("Name is required.");
        }
        if (GoBytes.length(request.name()) > 200) {
            throw HttpException.invalid("Name must be 200 characters or fewer.");
        }
        if (!CheckType.ALL.contains(type)) {
            throw HttpException.invalid("Check type must be one of: http, tcp, browser.");
        }
        if (request.intervalSeconds() < SyntheticsSettings.MIN_INTERVAL_SECONDS
                || request.intervalSeconds() > SyntheticsSettings.MAX_INTERVAL_SECONDS) {
            throw HttpException.invalid("Interval must be between 30 seconds and 24 hours.");
        }
        if (request.timeoutSeconds() < 1 || request.timeoutSeconds() > SyntheticsSettings.MAX_TIMEOUT_SECONDS) {
            throw HttpException.invalid("Timeout must be between 1 and 120 seconds.");
        }
        if (request.failureThreshold() < 1 || request.failureThreshold() > 10) {
            throw HttpException.invalid("Failure threshold must be between 1 and 10.");
        }
        if (config == null) {
            throw HttpException.invalid("Check configuration is required.");
        }
        switch (type) {
            case CheckType.HTTP -> http(decode(config, HttpCheckConfig.class), request, previous);
            case CheckType.TCP -> tcp(decode(config, TcpCheckConfig.class));
            default -> browser(decode(config, BrowserCheckConfig.class));
        }
    }

    private static <T> T decode(RawJson config, Class<T> type) {
        try {
            return RawJson.decode(config, type);
        } catch (IOException e) {
            throw HttpException.invalid("The check configuration is not valid JSON.");
        }
    }

    private void http(HttpCheckConfig cfg, SyntheticCheckController.CheckRequest request, SyntheticCheck previous) {
        String hostError = HostHeader.of(cfg).error();
        // A monitor saved before Host headers were checked can still be paused and have its other settings changed.
        if (hostError != null && !keepsSavedConfig(cfg, request, previous)) {
            throw HttpException.invalid(hostError);
        }
        String url = cfg.url().strip();
        if (url.isEmpty()) {
            throw HttpException.invalid("URL is required.");
        }
        if (!isWebAddress(url)) {
            throw HttpException.invalid("The URL must be a valid http:// or https:// address.");
        }
        if (!cfg.method().isEmpty() && !HTTP_METHODS.contains(cfg.method().toUpperCase(Locale.ROOT))) {
            throw HttpException.invalid("Method must be one of: GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS.");
        }
        try {
            GoRegex.compile(cfg.assertions().bodyRegex());
        } catch (GoRegex.SyntaxException e) {
            throw HttpException.invalid("The body regex is not a valid regular expression.");
        }
        List<Integer> codes = cfg.assertions().statusCodes();
        if (codes != null && codes.stream().anyMatch(code -> code == null || code < 100 || code > 599)) {
            throw HttpException.invalid("Expected status codes must be between 100 and 599.");
        }
        // Only the friendly refusal: the probe checks the address again when it connects.
        String privateTarget = allowPrivateTargets ? null : Netguard.validateUrl(url, false);
        if (privateTarget != null) {
            throw HttpException.invalid(privateTarget);
        }
    }

    private static boolean keepsSavedConfig(HttpCheckConfig cfg, SyntheticCheckController.CheckRequest request, SyntheticCheck previous) {
        if (previous == null || (!previous.enabled() && Boolean.TRUE.equals(request.enabled()))) {
            return false;
        }
        try {
            return RawJson.decode(previous.config(), HttpCheckConfig.class).equals(cfg);
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean isWebAddress(String raw) {
        try {
            Url url = Url.parse(raw);
            return Set.of("http", "https").contains(url.scheme()) && !url.host().isEmpty();
        } catch (Url.ParseException e) {
            return false;
        }
    }

    private static void tcp(TcpCheckConfig cfg) {
        if (cfg.host().isBlank()) {
            throw HttpException.invalid("Host is required.");
        }
        if (cfg.port() < 1 || cfg.port() > 65535) {
            throw HttpException.invalid("Port must be between 1 and 65535.");
        }
    }

    private static void browser(BrowserCheckConfig cfg) {
        if (cfg.script().isBlank()) {
            throw HttpException.invalid("A Playwright test script is required.");
        }
        if (GoBytes.length(cfg.script()) > MAX_SCRIPT_BYTES) {
            throw HttpException.invalid("The test script must be 100KB or smaller.");
        }
    }
}
