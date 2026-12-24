package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.symbolication.Symbolicator;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.util.Map;
import java.util.Set;

/** Projects that upload source maps or symbols, whose stack traces are resolved before they are grouped and stored. */
@Singleton
public final class SourceMapped {
    private static final Set<String> JAVASCRIPT =
            Set.of("react", "svelte", "vuejs", "jquery", "nextjs", "nestjs", "express", "remix", "react-native");

    private final Symbolicator symbolicator;

    @Inject
    SourceMapped(Symbolicator symbolicator) {
        this.symbolicator = symbolicator;
    }

    public static boolean isJavaScript(Project project) {
        return project.sourceMapToken() != null && JAVASCRIPT.contains(project.framework());
    }

    /**
     * The trace is in the form the native SDKs send.
     *
     * @param proguardUuid the mapping of an Android build, or ""
     */
    public String resolve(Project project, String trace, Map<String, String> debugIds, String proguardUuid) {
        if (project.sourceMapToken() == null) {
            return trace;
        }
        if (JAVASCRIPT.contains(project.framework())) {
            return symbolicator.resolveJs(project, trace, debugIds);
        }
        return switch (project.framework()) {
            case "flutter" -> symbolicator.resolveDart(project, trace);
            case "ios" -> symbolicator.resolveIos(project, trace);
            case "android" -> symbolicator.resolveAndroid(project, trace, proguardUuid);
            default -> trace;
        };
    }
}
