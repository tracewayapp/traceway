package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.models.synthetics.CheckStatus;
import java.time.Instant;

/**
 * One executed run: the probe's result, who executed it and when.
 *
 * @param screenshotKey where an already stored screenshot is, else empty
 * @param outputKey     where already stored output is, else empty
 */
public record Outcome(ProbeResult result, String executedBy, Instant executedAt, String screenshotKey, String outputKey) {
    public Outcome(ProbeResult result, String executedBy, Instant executedAt) {
        this(result, executedBy, executedAt, "", "");
    }

    String status() {
        return result.up() ? CheckStatus.UP : CheckStatus.DOWN;
    }

    boolean hasScreenshot() {
        return result.screenshot() != null && result.screenshot().length > 0;
    }

    boolean hasOutput() {
        return !result.output().isEmpty();
    }

    Outcome storedAs(String screenshot, String output) {
        return new Outcome(result, executedBy, executedAt, screenshot, output);
    }
}
