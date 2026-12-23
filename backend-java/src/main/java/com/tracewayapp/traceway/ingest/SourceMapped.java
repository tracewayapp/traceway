package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.symbolication.Symbolicator;

import java.util.Map;
import java.util.Set;

/** Projects that upload source maps or symbols, whose stack traces are resolved before they are grouped and stored. */
public final class SourceMapped {
    private static final Set<String> JAVASCRIPT =
            Set.of("react", "svelte", "vuejs", "jquery", "nextjs", "nestjs", "express", "remix", "react-native");

    private SourceMapped() {}

    public static boolean isJavaScript(Project project) {
        return project.sourceMapToken() != null && JAVASCRIPT.contains(project.framework());
    }

    /**
     * The trace is in the form the native SDKs send.
     *
     * @param proguardUuid the mapping of an Android build, or ""
     */
    public static String resolve(Project project, String trace, Map<String, String> debugIds, String proguardUuid) {
        if (project.sourceMapToken() == null) {
            return trace;
        }
        if (JAVASCRIPT.contains(project.framework())) {
            return Symbolicator.get().resolveJs(project, trace, debugIds);
        }
        return switch (project.framework()) {
            case "flutter" -> Symbolicator.get().resolveDart(project, trace);
            case "ios" -> Symbolicator.get().resolveIos(project, trace);
            case "android" -> Symbolicator.get().resolveAndroid(project, trace, proguardUuid);
            default -> trace;
        };
    }
}
