package com.tracewayapp.traceway.clientmetrics;

/** What one request contributed, in data points. */
public record IngestResult(int accepted, int dropped) {}
