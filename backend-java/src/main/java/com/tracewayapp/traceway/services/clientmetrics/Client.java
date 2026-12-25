package com.tracewayapp.traceway.services.clientmetrics;

/**
 * What the server knows about the sender of a request. Only the country is ever stored.
 *
 * @param country an ISO 3166-1 alpha-2 code, or "" when it is not known
 */
public record Client(String ip, String country) {}
