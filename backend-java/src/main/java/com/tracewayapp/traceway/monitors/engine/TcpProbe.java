package com.tracewayapp.traceway.monitors.engine;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.monitors.model.SyntheticCheck;
import com.tracewayapp.traceway.monitors.model.TcpCheckConfig;
import com.tracewayapp.traceway.net.CallContext;
import com.tracewayapp.traceway.net.Dialer;
import com.tracewayapp.traceway.net.HostPort;
import com.tracewayapp.traceway.net.NetException;
import com.tracewayapp.traceway.net.Tls;
import com.tracewayapp.traceway.netguard.Netguard;
import com.tracewayapp.traceway.util.GoBytes;
import com.tracewayapp.traceway.util.GoQuote;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Opens a TCP or TLS connection, optionally sends text and waits for an answer. */
final class TcpProbe implements Probe {
    private static final int MAX_READ_BYTES = 64 << 10;
    private static final int PREVIEW_BYTES = 200;

    private final Dialer dialer;

    TcpProbe(boolean allowPrivateTargets) {
        this.dialer = allowPrivateTargets ? Dialer.DIRECT : Netguard.GUARDED;
    }

    @Override
    public ProbeResult run(CallContext ctx, SyntheticCheck check) {
        TcpCheckConfig cfg;
        try {
            cfg = RawJson.decode(check.config(), TcpCheckConfig.class);
        } catch (IOException e) {
            return ProbeResult.down(0, "invalid check config: " + e.getMessage());
        }
        if (cfg.host().isEmpty() || cfg.port() < 1 || cfg.port() > 65535) {
            return ProbeResult.down(0, "invalid host or port");
        }
        long started = System.nanoTime();
        try (Socket raw = dialer.dial(ctx, new HostPort(cfg.host(), cfg.port()))) {
            return overConnection(ctx, cfg, raw, started);
        } catch (IOException e) {
            return ProbeResult.down(Probe.millisSince(started), NetException.text(e));
        }
    }

    private static ProbeResult overConnection(CallContext ctx, TcpCheckConfig cfg, Socket raw, long started) throws IOException {
        Socket socket = raw;
        int tlsDays = -1;
        if (cfg.useTls()) {
            Tls.Connection tls;
            try {
                tls = Tls.handshake(ctx, raw, cfg.host(), Tls.Config.DEFAULT);
            } catch (NetException e) {
                return ProbeResult.down(Probe.millisSince(started), "TLS handshake failed: " + e.getMessage());
            }
            socket = tls.socket();
            tlsDays = Probe.daysLeft(tls.peer());
        }
        String error = exchange(cfg, socket);
        double latency = Probe.millisSince(started);
        if (error.isEmpty() && cfg.tlsMinDaysRemaining() > 0) {
            if (tlsDays < 0) {
                error = "TLS expiry assertion set but the check does not use TLS";
            } else if (tlsDays < cfg.tlsMinDaysRemaining()) {
                error = "TLS certificate expires in " + tlsDays + " days (minimum " + cfg.tlsMinDaysRemaining() + ")";
            }
        }
        ProbeResult result = error.isEmpty() ? ProbeResult.up(latency) : ProbeResult.down(latency, error);
        return result.withAnswer(0, tlsDays);
    }

    /** Sends the payload and waits for the expected text; returns what went wrong, or an empty text. */
    private static String exchange(TcpCheckConfig cfg, Socket socket) {
        if (!cfg.sendPayload().isEmpty()) {
            try {
                socket.getOutputStream().write(cfg.sendPayload().getBytes(StandardCharsets.UTF_8));
                socket.getOutputStream().flush();
            } catch (IOException e) {
                return "write failed: " + NetException.text(e);
            }
        }
        if (cfg.expectContains().isEmpty()) {
            return "";
        }
        byte[] received = readUntil(socket, cfg.expectContains());
        if (GoBytes.contains(received, cfg.expectContains())) {
            return "";
        }
        return "response does not contain " + GoQuote.quote(cfg.expectContains()) + " (got "
                + GoQuote.quote(Arrays.copyOf(received, Math.min(received.length, PREVIEW_BYTES))) + ")";
    }

    /** Reads until the text is there, the other side closes, the time is up or enough was read. */
    private static byte[] readUntil(Socket socket, String expected) {
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        try {
            for (int n; received.size() < MAX_READ_BYTES && (n = socket.getInputStream().read(buffer)) >= 0; ) {
                received.write(buffer, 0, n);
                if (GoBytes.contains(received.toByteArray(), expected)) {
                    break;
                }
            }
        } catch (IOException e) {
            // What arrived before the failure decides.
        }
        return received.toByteArray();
    }
}
