package com.tracewayapp.traceway.services.projects;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.util.TextFormat;
import java.util.List;
import java.util.regex.Pattern;

/** Which names and frameworks a project may have. */
public final class ProjectValidation {
    public static final List<String> VALID_FRAMEWORKS = List.of("gin", "fiber", "chi", "fasthttp", "stdlib", "custom", "react",
            "svelte", "vuejs", "nextjs", "nestjs", "express", "remix", "jquery", "react-native", "hono", "cloudflare",
            "opentelemetry", "symfony", "laravel", "django", "flutter", "android", "ios");

    public static final String INVALID_FRAMEWORK = "Framework must be one of: " + String.join(", ", VALID_FRAMEWORKS);

    private static final int MAX_NAME_LENGTH = 100;
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9\\t\\n\\f\\r \\-_]+");

    private ProjectValidation() {}

    /** Refuses with 422 what a project cannot be called or be made with. */
    public static void check(String name, String framework) {
        String problem = validateNew(name, framework);
        if (!problem.isEmpty()) {
            throw ApiException.invalid(problem);
        }
    }

    /**
     * As {@link #check}, for a project that is made. A client that offers a framework the server does not know is out of step with
     * it, which is reported.
     */
    static void checkNew(String name, String framework, String report) {
        if (validateName(name).isEmpty()) {
            reportUnknown(framework, report);
        }
        check(name, framework);
    }

    public static void reportUnknown(String framework, String report) {
        if (!VALID_FRAMEWORKS.contains(framework)) {
            Monitoring.captureMessage(report + ": " + framework);
        }
    }

    /** What is wrong with the name, {@code ""} when nothing is. */
    public static String validateName(String name) {
        int length = TextFormat.runeCount(name);
        if (length < 1 || length > MAX_NAME_LENGTH) {
            return "Project name must be between 1 and 100 characters";
        }
        return NAME.matcher(name).matches() ? ""
                : "Project name can only contain letters, numbers, spaces, hyphens, and underscores";
    }

    /** What is wrong with the name or the framework, {@code ""} when nothing is. */
    public static String validateNew(String name, String framework) {
        String problem = validateName(name);
        if (!problem.isEmpty()) {
            return problem;
        }
        return VALID_FRAMEWORKS.contains(framework) ? "" : INVALID_FRAMEWORK;
    }
}
