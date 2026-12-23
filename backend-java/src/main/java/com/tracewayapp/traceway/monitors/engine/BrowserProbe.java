package com.tracewayapp.traceway.monitors.engine;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.monitors.browser.BrowserException;
import com.tracewayapp.traceway.monitors.browser.Playwright;
import com.tracewayapp.traceway.monitors.model.BrowserCheckConfig;
import com.tracewayapp.traceway.monitors.model.SyntheticCheck;
import com.tracewayapp.traceway.net.CallContext;

import java.io.IOException;

/** Runs a check's Playwright test in this process's own harness (embedded mode). */
final class BrowserProbe implements Probe {
    private final Playwright playwright;

    BrowserProbe(Playwright playwright) {
        this.playwright = playwright;
    }

    @Override
    public ProbeResult run(CallContext ctx, SyntheticCheck check) {
        BrowserCheckConfig cfg;
        try {
            cfg = RawJson.decode(check.config(), BrowserCheckConfig.class);
        } catch (IOException e) {
            return ProbeResult.down(0, "invalid check config: " + e.getMessage());
        }
        long started = System.nanoTime();
        Playwright.Result result;
        try {
            result = playwright.run(ctx, cfg.script(), cfg.env(), SyntheticsSettings.timeout(check));
        } catch (BrowserException e) {
            return ProbeResult.down(Probe.millisSince(started), "browser run failed to start: " + e.getMessage());
        }
        double latency = result.durationMs() > 0 ? result.durationMs() : Probe.millisSince(started);
        if (result.passed()) {
            return ProbeResult.up(latency);
        }
        return ProbeResult.down(latency, result.error()).withArtifacts(result.screenshot(), result.output().strip());
    }
}
