package com.tracewayapp.traceway.dto.synthetics;

/** A time range, empty at an end that is left open. */
public record CheckOverviewRequest(String fromDate, String toDate) {}
