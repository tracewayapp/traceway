package com.tracewayapp.traceway.services.synthetics;

/**
 * What a probe saw.
 *
 * @param error            why it is down; empty when up
 * @param statusCode       of the HTTP answer, 0 without one
 * @param tlsDaysRemaining until the certificate expires, -1 without TLS
 * @param screenshot       of a failed browser test, or null
 * @param output           the end of what a failed browser test printed
 */
public record ProbeResult(boolean up, double latencyMs, int statusCode, String error, int tlsDaysRemaining, byte[] screenshot,
                          String output) {
    static ProbeResult up(double latencyMs) {
        return new ProbeResult(true, latencyMs, 0, "", -1, null, "");
    }

    public static ProbeResult down(double latencyMs, String error) {
        return new ProbeResult(false, latencyMs, 0, error, -1, null, "");
    }

    ProbeResult withAnswer(int code, int tlsDays) {
        return new ProbeResult(up, latencyMs, code, error, tlsDays, screenshot, output);
    }

    ProbeResult withArtifacts(byte[] image, String text) {
        return new ProbeResult(up, latencyMs, statusCode, error, tlsDaysRemaining, image, text);
    }
}
