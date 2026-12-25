package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import com.tracewayapp.traceway.net.CallContext;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;

/** Executes one kind of check. The context ends when the check's timeout is over. */
@FunctionalInterface
interface Probe {
    ProbeResult run(CallContext ctx, SyntheticCheck check);

    static double millisSince(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1000 / 1000.0;
    }

    /** Whole days until the certificate expires, never negative. */
    static int daysLeft(X509Certificate certificate) {
        return certificate == null ? -1
                : (int) Math.max(0, Duration.between(Instant.now(), certificate.getNotAfter().toInstant()).toDays());
    }
}
