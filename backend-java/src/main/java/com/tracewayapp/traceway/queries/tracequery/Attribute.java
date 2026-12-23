package com.tracewayapp.traceway.queries.tracequery;

import java.util.Set;

/**
 * A value of a span that a query names.
 *
 * @param scope span, resource, event, link, instrumentation, or empty for the span and then the resource
 * @param intrinsic null for an attribute
 * @param text as the query wrote it
 */
record Attribute(String scope, String name, Intrinsic intrinsic, String text) {
    private static final Set<String> SCOPES = Set.of("span", "resource", "event", "link", "instrumentation");

    static Attribute of(Intrinsic intrinsic, String text) {
        return new Attribute("", text, intrinsic, text);
    }

    static boolean isScope(String scope) {
        return SCOPES.contains(scope);
    }

    boolean isIntrinsic(Intrinsic wanted) {
        return intrinsic == wanted;
    }

    boolean isOfTrace() {
        return intrinsic != null && intrinsic.isOfTrace();
    }

    boolean isOfEvent() {
        return scope.equals("event") || intrinsic == Intrinsic.EVENT_NAME || intrinsic == Intrinsic.EVENT_TIME_SINCE_START;
    }

    boolean isOfLink() {
        return scope.equals("link") || intrinsic == Intrinsic.LINK_TRACE_ID || intrinsic == Intrinsic.LINK_SPAN_ID;
    }
}
