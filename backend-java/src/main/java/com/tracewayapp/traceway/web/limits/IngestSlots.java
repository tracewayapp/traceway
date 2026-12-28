package com.tracewayapp.traceway.web.limits;

/**
 * How many small uploads per CPU are processed at once when {@code INGEST_MAX_CONCURRENT} is not set. A larger one takes up to
 * {@link #LARGEST} of the places.
 */
public record IngestSlots(int perCpu) {
    public static final IngestSlots DEFAULT = new IngestSlots(16);

    static final int LARGEST = 4;
    /** Uploads that wait for the same commit or the same answer of ClickHouse cost little memory only while they are small. */
    private static final int BYTES_PER_PLACE = 128 << 10;

    /** @param bytes as sent, compressed or not; 0 or less when the client did not say */
    static int placesOf(long bytes) {
        return bytes <= 0 ? LARGEST : (int) Math.min(LARGEST, 1 + (bytes - 1) / BYTES_PER_PLACE);
    }
}
