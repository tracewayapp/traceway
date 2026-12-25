package com.tracewayapp.traceway.dto.slo;

/** The part of an objective's history to draw. */
public record SloSeriesRequest(String fromDate, String toDate, int intervalMinutes) {}
