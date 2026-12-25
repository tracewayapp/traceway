package com.tracewayapp.traceway.models.synthetics;

import java.util.Map;

/** {@code synthetic_checks.config} of a browser monitor: a Playwright test and its environment. */
public record BrowserCheckConfig(String script, Map<String, String> env) {
    public BrowserCheckConfig {
        script = script == null ? "" : script;
    }
}
