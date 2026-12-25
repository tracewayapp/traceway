package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.models.synthetics.CheckResult;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** What anybody sees of a public status page: no ids, no error messages, and latencies as zero. */
public record PublicStatusPageResponse(String name, String description, boolean hasLogo, List<Check> checks,
        List<PastIncident> pastIncidents, Instant generatedAt) {

    /** @param uptimePct null while nothing was measured */
    public record Check(String name, String checkType, String status, @Nullable Double uptimePct,
            List<CheckResult.SeriesPoint> days, List<Outage> incidents) {}

    public record Outage(Instant startedAt, @Nullable Instant resolvedAt) {}

    public record PastIncident(String title, Instant startedAt, @Nullable Instant resolvedAt, List<Update> updates) {}

    public record Update(String status, String message, Instant createdAt) {}
}
