package com.tracewayapp.traceway.services.clientmetrics;

/** What one request contributed, in data points. */
public record IngestResult(int accepted, int dropped) {}
