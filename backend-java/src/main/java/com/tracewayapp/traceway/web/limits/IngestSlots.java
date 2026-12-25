package com.tracewayapp.traceway.web.limits;

/** How many uploads per CPU are processed at once when {@code INGEST_MAX_CONCURRENT} is not set. */
public record IngestSlots(int perCpu) {
    public static final IngestSlots DEFAULT = new IngestSlots(4);
}
