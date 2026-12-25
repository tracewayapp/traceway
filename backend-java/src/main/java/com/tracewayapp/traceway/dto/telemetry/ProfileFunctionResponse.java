package com.tracewayapp.traceway.dto.telemetry;

/**
 * How much one function counts in a profile.
 *
 * @param flat what the function counts itself
 * @param cum the same with everything it calls
 */
public record ProfileFunctionResponse(String name, long flat, long cum, double flatPct, double cumPct) {}
