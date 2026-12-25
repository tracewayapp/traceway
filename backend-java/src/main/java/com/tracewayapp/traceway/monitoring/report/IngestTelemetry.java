package com.tracewayapp.traceway.monitoring.report;

import com.tracewayapp.traceway.services.ingest.IngestMetrics;
import java.util.Locale;
import org.springframework.stereotype.Component;

/** Passes what ingest tells about itself on to self-monitoring. */
@Component
public class IngestTelemetry implements IngestMetrics {
    IngestTelemetry() {
}

    @Override
    public void started() {
        com.tracewayapp.traceway.monitoring.IngestMetrics.started();
    }

    @Override
    public void finished() {
        com.tracewayapp.traceway.monitoring.IngestMetrics.finished();
    }

    @Override
    public void stored(Batch batch) {
        com.tracewayapp.traceway.monitoring.IngestMetrics.batch(name(batch.signal()), batch.table(), batch.convertMillis(),
                batch.insertMillis(), batch.rows(), batch.bodyBytes());
    }

    @Override
    public void logsReceived(int records) {
        com.tracewayapp.traceway.monitoring.IngestMetrics.logsReceived(records);
    }

    @Override
    public void logsAccepted(int records) {
        com.tracewayapp.traceway.monitoring.IngestMetrics.logsAccepted(records);
    }

    @Override
    public void logsDropped(int records, boolean saturated) {
        com.tracewayapp.traceway.monitoring.IngestMetrics.logsDropped(records, saturated);
    }

    @Override
    public void healthchecksDropped(Signal signal, int requests) {
        com.tracewayapp.traceway.monitoring.IngestMetrics.healthchecksDropped(name(signal), requests);
    }

    @Override
    public void planLimited(int organizationId) {
        com.tracewayapp.traceway.monitoring.IngestMetrics.rateLimited(organizationId);
    }

    @Override
    public void recordingUploads(Uploads uploads) {
        com.tracewayapp.traceway.monitoring.IngestMetrics.recordingUploader(uploads.queued(), uploads.inFlight(), uploads.uploaded(),
                uploads.dropped(), uploads.failed());
    }

    private static String name(Signal signal) {
        return signal.name().toLowerCase(Locale.ROOT);
    }
}
