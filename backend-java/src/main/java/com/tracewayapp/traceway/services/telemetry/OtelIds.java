package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.util.Strings;
import java.util.regex.Pattern;

/** Trace and span ids as they are stored: lowercase hex without dashes. */
final class OtelIds {
    private OtelIds() {}

    private static final Pattern TRACE = Pattern.compile("(?=0*[1-9a-fA-F])[0-9a-fA-F]{32}");
    /** 8 bytes for OpenTelemetry. A span of the native protocol keeps its client's 16 byte id. */
    private static final Pattern SPAN = Pattern.compile("[0-9a-fA-F]{16}|[0-9a-fA-F]{32}");

    /** Accepts the UUID spelling the native SDKs show. */
    static String normalize(String traceId) {
        return Strings.toLower(Strings.trimSpace(traceId).replace("-", ""));
    }

    static boolean isTrace(String id) {
        return TRACE.matcher(id).matches();
    }

    static boolean isSpan(String id) {
        return SPAN.matcher(id).matches();
    }
}
