package com.tracewayapp.traceway.services.clientmetrics;

/** Knows how many backend instances share the traffic, so the caps per address and project are divided among them. */
@FunctionalInterface
public interface BackendInstances {
    /** At least this one. */
    int instances();
}
