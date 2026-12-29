package com.tracewayapp.traceway.web.limits;

/**
 * How many small uploads per CPU are processed at once when neither {@code INGEST_MAX_CONCURRENT} nor
 * {@code INGEST_SLOTS_PER_CPU} is set. A larger one takes up to {@link #LARGEST} of the places.
 */
public record IngestSlots(int perCpu) {
    public static final IngestSlots DEFAULT = new IngestSlots(16);

    static final int LARGEST = 4;
    /** A larger number in {@code INGEST_SLOTS_PER_CPU} is a mistake. */
    private static final int MAX_PER_CPU = 1024;
    /** Uploads that wait for the same commit or the same answer of ClickHouse cost little memory only while they are small. */
    private static final int BYTES_PER_PLACE = 128 << 10;

    /** @param set by the operator, 0 when nothing is */
    int orSet(int set) {
        return set > 0 && set <= MAX_PER_CPU ? set : perCpu;
    }

    /** @param bytes as sent, compressed or not; 0 or less when the client did not say */
    static int placesOf(long bytes) {
        return bytes <= 0 ? LARGEST : (int) Math.min(LARGEST, 1 + (bytes - 1) / BYTES_PER_PLACE);
    }
}
