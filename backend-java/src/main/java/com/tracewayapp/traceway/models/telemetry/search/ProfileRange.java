package com.tracewayapp.traceway.models.telemetry.search;

/** One type of measurement of one service over a time range. */
public record ProfileRange(Window window, String service, String type) {}
