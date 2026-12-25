package com.tracewayapp.traceway.models.telemetry;

import java.util.UUID;

/** A project a whole trace is read from. */
public record TraceProject(UUID id, String name) {}
