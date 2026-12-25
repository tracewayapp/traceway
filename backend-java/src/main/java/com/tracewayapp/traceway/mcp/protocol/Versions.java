package com.tracewayapp.traceway.mcp.protocol;

import java.util.List;

/** The revisions of the protocol. They are dates, so the later one compares greater. */
final class Versions {
    /** The first without sessions, which this server does not serve: it answers with the revisions it does. */
    static final String STATELESS = "2026-07-28";
    static final String WITHOUT_BATCHES = "2025-06-18";
    /** What a request without the version header is taken for. */
    static final String UNSPECIFIED = "2025-03-26";
    static final List<String> SERVED = List.of("2025-11-25", WITHOUT_BATCHES, UNSPECIFIED, "2024-11-05");
    /** What the header may name. */
    static final List<String> KNOWN = List.of(STATELESS, SERVED.get(0), SERVED.get(1), SERVED.get(2), SERVED.get(3));

    /** Where a request names its revision. */
    static final String META_KEY = "io.modelcontextprotocol/protocolVersion";

    private Versions() {}

    static boolean from(String version, String since) {
        return version.compareTo(since) >= 0;
    }

    /** What an initialize request gets: the revision it asks for, or the latest one. */
    static String negotiate(String asked) {
        return SERVED.contains(asked) ? asked : SERVED.getFirst();
    }
}
