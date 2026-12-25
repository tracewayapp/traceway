package com.tracewayapp.traceway.dto.telemetry;

/**
 * One more condition on a built-in field than the one that has a place of its own in the request.
 *
 * @param op {@code =}, {@code !=}, {@code ~=} for a part of the text, or {@code !~=}
 */
public record FieldFilter(String field, String op, String value) {}
