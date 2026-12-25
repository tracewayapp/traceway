package com.tracewayapp.traceway.models.synthetics;

/** {@code synthetic_checks.config} of a TCP monitor. */
public record TcpCheckConfig(String host, int port, boolean useTls, String sendPayload, String expectContains,
                             int tlsMinDaysRemaining) {
    public TcpCheckConfig {
        host = host == null ? "" : host;
        sendPayload = sendPayload == null ? "" : sendPayload;
        expectContains = expectContains == null ? "" : expectContains;
    }
}
