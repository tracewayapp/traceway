package com.tracewayapp.traceway.models.telemetry.search;


/** A condition on one attribute. */
public record AttributeFilter(String key, String value, boolean exclude, boolean contains) {
}
