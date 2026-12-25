package com.tracewayapp.traceway.services.ingest;

import com.tracewayapp.traceway.lifecycle.BackgroundWork;
import com.tracewayapp.traceway.lifecycle.ShutdownClock;
import com.tracewayapp.traceway.services.clientmetrics.ClientMetrics;
import com.tracewayapp.traceway.services.recordings.RecordingUploader;
import com.tracewayapp.traceway.services.symbolication.upload.SourceMapFlattening;
import org.springframework.stereotype.Component;

/** Stores what uploads leave behind in memory: recordings and client metrics. */
@Component
class IngestWork extends BackgroundWork {
    private final RecordingUploader recordingUploader;
    private final ClientMetrics clientMetrics;
    private final SourceMapFlattening sourceMapFlattening;
    private final IngestDrain ingestDrain;
    private final ReportListeners reportListeners;
    private final ShutdownClock clock;
    private Thread flattening;

    IngestWork(RecordingUploader recordingUploader, ClientMetrics clientMetrics, SourceMapFlattening sourceMapFlattening,
            IngestDrain ingestDrain, ReportListeners reportListeners, ShutdownClock clock) {
        this.recordingUploader = recordingUploader;
        this.clientMetrics = clientMetrics;
        this.sourceMapFlattening = sourceMapFlattening;
        this.ingestDrain = ingestDrain;
        this.reportListeners = reportListeners;
        this.clock = clock;
    }

    @Override
    protected void begin() {
        recordingUploader.start();
        clientMetrics.pipeline().start();
        flattening = sourceMapFlattening.start();
    }

    /** New uploads are refused first, so nothing arrives behind the buffers that are emptied after. */
    @Override
    protected void end() {
        flattening.interrupt();
        ingestDrain.stop();
        Thread lastReport = Thread.ofVirtual().name("last-report").start(() -> reportListeners.lastStored(clock.timeLeft()));
        recordingUploader.close();
        try {
            lastReport.join(clock.timeLeft());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        clientMetrics.pipeline().stop();
    }
}
