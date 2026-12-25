package com.tracewayapp.traceway.services.ingest;

/** Decides what uploads of an organization may still store. It is asked for every upload and has to answer from memory. */
@FunctionalInterface
public interface IngestPlan {
    IngestPermission permission(int organizationId);
}
