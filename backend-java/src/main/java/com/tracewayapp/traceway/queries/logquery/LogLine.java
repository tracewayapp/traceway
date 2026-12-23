package com.tracewayapp.traceway.queries.logquery;

import java.util.Map;

/** What a query sees of a log record. @param nanos its time since 1970 */
public record LogLine(
    long nanos, String traceId, String spanId, String severityText, int severityNumber, String serviceName, String body,
    Map<String, String> resourceAttributes, String scopeName, Map<String, String> scopeAttributes,
    Map<String, String> logAttributes
) {}
