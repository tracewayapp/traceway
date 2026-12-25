package com.tracewayapp.traceway.symbolicator;

import com.tracewayapp.traceway.models.projects.Project;
import java.util.Map;

/**
 * Rewrites the stack traces ingest receives into source positions. Every method returns the trace unchanged when nothing
 * uploaded matches it, and never fails an ingest. The default resolves nothing.
 */
public interface Symbolicator {
    Symbolicator PASS_THROUGH = new Symbolicator() {};

    /**
     * @param stackTrace a trace in the form {@link JsStack#canonicalize} writes, which the native SDKs also send
     * @param debugIds ECMA-426 debug ids by bundle file name, or null
     */
    default String resolveJs(Project project, String stackTrace, Map<String, String> debugIds) {
        return stackTrace;
    }

    /** @param proguardUuid the build's mapping id, or "" */
    default String resolveAndroid(Project project, String stackTrace, String proguardUuid) {
        return stackTrace;
    }

    default String resolveDart(Project project, String stackTrace) {
        return stackTrace;
    }

    default String resolveIos(Project project, String stackTrace) {
        return stackTrace;
    }
}
