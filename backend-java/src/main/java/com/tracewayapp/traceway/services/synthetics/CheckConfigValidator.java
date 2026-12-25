package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.config.SyntheticsSettings;
import com.tracewayapp.traceway.dto.synthetics.CheckRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.synthetics.BrowserCheckConfig;
import com.tracewayapp.traceway.models.synthetics.CheckType;
import com.tracewayapp.traceway.models.synthetics.HttpCheckConfig;
import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import com.tracewayapp.traceway.models.synthetics.TcpCheckConfig;
import com.tracewayapp.traceway.net.Netguard;
import com.tracewayapp.traceway.net.Url;
import com.tracewayapp.traceway.query.text.QueryRegex;
import com.tracewayapp.traceway.util.Utf8;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;

/** The rules the configuration of a monitor has to meet before it is saved. */
@Component
class CheckConfigValidator {
    private static final Set<String> HTTP_METHODS = Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");
    private static final int MAX_SCRIPT_BYTES = 100 << 10;

    private final boolean allowPrivateTargets;

    CheckConfigValidator(SyntheticsSettings settings) {
        this.allowPrivateTargets = settings.privateTargets();
    }

    /** @param saved the monitor an edit changes, null for a new one */
    void check(CheckRequest request, @Nullable SyntheticCheck saved) {
        switch (request.checkType()) {
            case CheckType.HTTP -> http(decode(request.config(), HttpCheckConfig.class), request, saved);
            case CheckType.TCP -> tcp(decode(request.config(), TcpCheckConfig.class));
            default -> browser(decode(request.config(), BrowserCheckConfig.class));
        }
    }

    private static <T> T decode(RawJson config, Class<T> type) {
        try {
            return RawJson.decode(config, type);
        } catch (JacksonException e) {
            throw ApiException.invalid("The check configuration is not valid JSON.");
        }
    }

    private void http(HttpCheckConfig config, CheckRequest request, @Nullable SyntheticCheck saved) {
        String hostError = HostHeader.of(config).error();
        // A monitor saved before Host headers were checked can still be paused and have its other settings changed.
        if (hostError != null && !keepsSavedConfig(config, request, saved)) {
            throw ApiException.invalid(hostError);
        }
        String url = config.url().strip();
        if (url.isEmpty()) {
            throw ApiException.invalid("URL is required.");
        }
        if (!isWebAddress(url)) {
            throw ApiException.invalid("The URL must be a valid http:// or https:// address.");
        }
        if (!config.method().isEmpty() && !HTTP_METHODS.contains(config.method().toUpperCase(Locale.ROOT))) {
            throw ApiException.invalid("Method must be one of: GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS.");
        }
        try {
            QueryRegex.compile(config.assertions().bodyRegex());
        } catch (QueryRegex.SyntaxException e) {
            throw ApiException.invalid("The body regex is not a valid regular expression.");
        }
        List<Integer> codes = config.assertions().statusCodes();
        if (codes != null && codes.stream().anyMatch(code -> code == null || code < 100 || code > 599)) {
            throw ApiException.invalid("Expected status codes must be between 100 and 599.");
        }
        // Only the friendly refusal: the probe checks the address again when it connects.
        String privateTarget = allowPrivateTargets ? null : Netguard.validateUrl(url, false);
        if (privateTarget != null) {
            throw ApiException.invalid(privateTarget);
        }
    }

    private static boolean keepsSavedConfig(HttpCheckConfig config, CheckRequest request, @Nullable SyntheticCheck saved) {
        if (saved == null || (!saved.enabled() && Boolean.TRUE.equals(request.enabled()))) {
            return false;
        }
        try {
            return RawJson.decode(saved.config(), HttpCheckConfig.class).equals(config);
        } catch (JacksonException e) {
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

    private static void tcp(TcpCheckConfig config) {
        if (config.host().isBlank()) {
            throw ApiException.invalid("Host is required.");
        }
        if (config.port() < 1 || config.port() > 65535) {
            throw ApiException.invalid("Port must be between 1 and 65535.");
        }
    }

    private static void browser(BrowserCheckConfig config) {
        if (config.script().isBlank()) {
            throw ApiException.invalid("A Playwright test script is required.");
        }
        if (Utf8.length(config.script()) > MAX_SCRIPT_BYTES) {
            throw ApiException.invalid("The test script must be 100KB or smaller.");
        }
    }
}
