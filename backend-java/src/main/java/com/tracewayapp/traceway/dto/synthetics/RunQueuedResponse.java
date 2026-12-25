package com.tracewayapp.traceway.dto.synthetics;

/** Says that a run was queued by hand. */
public record RunQueuedResponse(boolean queued) {
    public static final RunQueuedResponse DONE = new RunQueuedResponse(true);
}
