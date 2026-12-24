package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.ingest.IngestSlots;

/** What an application adds to the server it runs. */
public interface Additions {
    /** How many uploads are processed at once, unless the environment says so. */
    default IngestSlots ingestSlots() {
        return IngestSlots.DEFAULT;
    }

    /** Called when the server is built and none of its workers run yet. */
    default Module attachTo(ExtensionPoints server) {
        return () -> "extensions";
    }
}
