package com.tracewayapp.traceway.ingest.otlp;

import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.symbolication.JsStack;
import com.tracewayapp.traceway.symbolication.Symbolicator;
import com.tracewayapp.traceway.util.GoStrings;
import io.opentelemetry.proto.common.v1.KeyValue;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** The process or client that sent a batch: what its resource says, and how to symbolicate its stack traces. */
record Source(Project project, List<KeyValue> resource, String serviceName, String appVersion, String language, String proguardUuid) {
    private static final Set<String> JS_LANGUAGES = Set.of("webjs", "nodejs", "javascript", "typescript");
    private static final Set<String> ANDROID_LANGUAGES = Set.of("android", "java", "kotlin");
    private static final Set<String> IOS_LANGUAGES = Set.of("swift", "ios");

    static Source of(Project project, List<KeyValue> resource) {
        return new Source(project, resource, Attributes.string(resource, "service.name"),
                Attributes.string(resource, "service.version"), Attributes.string(resource, "telemetry.sdk.language"),
                Attributes.string(resource, "app.debug.proguard_uuid"));
    }

    Source withAppVersion(String version) {
        return new Source(project, resource, serviceName, version, language, proguardUuid);
    }

    boolean isJs() {
        return JS_LANGUAGES.contains(language.toLowerCase(Locale.ROOT));
    }

    boolean isAndroid() {
        return ANDROID_LANGUAGES.contains(normalizedLanguage());
    }

    private String normalizedLanguage() {
        return GoStrings.trimSpace(language).toLowerCase(Locale.ROOT);
    }

    /**
     * JS instrumentations are also recognizable by their scope when the SDK language is absent: npm scoped packages are an
     * npm-only naming convention, and Next.js's own tracer reports "next.js".
     */
    private boolean isJsScope(String scopeName) {
        return isJs() || (scopeName.startsWith("@") && scopeName.contains("/")) || scopeName.equals("next.js");
    }

    private boolean hasUploads() {
        return project.sourceMapToken() != null;
    }

    String symbolicateJs(String stackTrace, String scopeName, Map<String, String> debugIds) {
        if (!isJsScope(scopeName)) {
            return stackTrace;
        }
        String canonical = JsStack.canonicalize(stackTrace);
        return hasUploads() ? Symbolicator.get().resolveJs(project, canonical, debugIds) : canonical;
    }

    String symbolicateAndroid(String stackTrace) {
        return isAndroid() && hasUploads() ? Symbolicator.get().resolveAndroid(project, stackTrace, proguardUuid) : stackTrace;
    }

    String symbolicateDart(String stackTrace) {
        return normalizedLanguage().equals("dart") && hasUploads()
                ? Symbolicator.get().resolveDart(project, stackTrace) : stackTrace;
    }

    String symbolicateIos(String stackTrace) {
        return IOS_LANGUAGES.contains(normalizedLanguage()) && hasUploads()
                ? Symbolicator.get().resolveIos(project, stackTrace) : stackTrace;
    }
}
