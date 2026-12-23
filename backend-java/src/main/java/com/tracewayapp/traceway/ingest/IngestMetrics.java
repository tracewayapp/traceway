package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.projects.Project;

/** What ingest tells the server's monitoring of itself. The default listens to nothing. */
public interface IngestMetrics {
    enum Signal { TRACES, METRICS, LOGS, PROFILES, NATIVE }

    /** One stored upload, by the table that took most of it: how long converting and storing took, and what it held. */
    record Batch(Signal signal, String table, double convertMillis, double insertMillis, int rows, int bodyBytes) {}

    /** Work handed to the recording uploader since the last report, and what it still holds. */
    record Uploads(int queued, int inFlight, long uploaded, long dropped, long failed) {}

    /** An upload handler began; {@link #finished} follows. */
    default void started() {}

    default void finished() {}

    default void stored(Batch batch) {}

    default void logsReceived(int records) {}

    default void logsAccepted(int records) {}

    /** @param saturated they were dropped because too many addresses are being tracked, not for their own volume */
    default void logsDropped(int records, boolean saturated) {}

    default void healthchecksDropped(Signal signal, int requests) {}

    /** An upload of which the organization's plan did not store everything. */
    default void planLimited(int organizationId) {}

    default void recordingUploads(Uploads uploads) {}

    final class Installed {
        private static volatile IngestMetrics metrics = new IngestMetrics() {};

        private Installed() {}
    }

    static IngestMetrics get() {
        return Installed.metrics;
    }

    static void install(IngestMetrics metrics) {
        Installed.metrics = metrics;
    }

    /** Counts the uploads being handled. */
    static Handler counted(Handler upload) {
        return c -> {
            IngestMetrics metrics = get();
            metrics.started();
            try {
                upload.handle(c);
            } finally {
                metrics.finished();
            }
        };
    }

    /** Reports the upload as plan limited when the project's organization may not store all of it. */
    static void reportPlan(Project project, IngestPermission permission) {
        if (project.organizationId() != null && !(permission.data() && permission.exceptions())) {
            get().planLimited(project.organizationId());
        }
    }
}
