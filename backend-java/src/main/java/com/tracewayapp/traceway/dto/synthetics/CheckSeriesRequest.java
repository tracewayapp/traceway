package com.tracewayapp.traceway.dto.synthetics;

/** A chart of a monitor's results; no interval is five minutes. */
public record CheckSeriesRequest(String fromDate, String toDate, int intervalMinutes) {}
