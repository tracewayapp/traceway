package com.tracewayapp.traceway.services.ingest;

/**
 * What an organization may still store. Always everything, unless an application that sells plans says otherwise
 * ({@link IngestPlan}).
 */
public record IngestPermission(boolean exceptions, boolean data, boolean replay) {
    public static final IngestPermission ALL = new IngestPermission(true, true, true);
}
