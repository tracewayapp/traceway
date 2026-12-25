package com.tracewayapp.traceway.query.logql;

/** An estimate of what a query reads. */
public record IndexStats(long streams, long chunks, long bytes, long entries) {}
