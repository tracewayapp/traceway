package com.tracewayapp.traceway.ingest;

/**
 * What an organization may still store. Always everything, unless an extension that sells plans says otherwise ({@link IngestPermissions}).
 */
public record IngestPermission(boolean exceptions, boolean data, boolean replay) {
    public static final IngestPermission ALL = new IngestPermission(true, true, true);
}
