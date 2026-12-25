package com.tracewayapp.traceway.services.sdkconfig.document;

import com.tracewayapp.traceway.json.OmitEmpty;

/** A step someone takes in the page: a click or hover on a selector, a navigation to a path, or a log line. */
public record BrowserEventMatcher(String type, String value, @OmitEmpty String mode) {}
