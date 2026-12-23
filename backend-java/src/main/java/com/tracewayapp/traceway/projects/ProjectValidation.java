package com.tracewayapp.traceway.projects;

import java.util.Set;
import java.util.regex.Pattern;

/** The project checks the create, update and batch endpoints share ({@code project.controller.go}). */
public final class ProjectValidation {
    private ProjectValidation() {}

    public static final Set<String> VALID_FRAMEWORKS = Set.of("gin", "fiber", "chi", "fasthttp", "stdlib", "custom",
            "react", "svelte", "vuejs", "nextjs", "nestjs", "express", "remix", "jquery", "react-native", "hono",
            "cloudflare", "opentelemetry", "symfony", "laravel", "django", "flutter", "android", "ios");

    public static final String INVALID_FRAMEWORK = "Framework must be one of: gin, fiber, chi, fasthttp, stdlib, custom, react, svelte, vuejs, nextjs, nestjs, express, remix, jquery, react-native, hono, cloudflare, opentelemetry, symfony, laravel, django, flutter, android, ios";

    /** Go's {@code ^[a-zA-Z0-9\s\-_]+$}: RE2's \s is ASCII whitespace. */
    static final Pattern NAME = Pattern.compile("^[a-zA-Z0-9\\t\\n\\f\\r \\-_]+$");
    static final Pattern PROFILE_LABEL_KEY = Pattern.compile("^[a-zA-Z0-9._:-]+$");

    /** {@code validateProjectName}: "" when valid. */
    public static String validateName(String name) {
        int n = name.codePointCount(0, name.length());
        if (n < 1 || n > 100) {
            return "Project name must be between 1 and 100 characters";
        }
        if (!NAME.matcher(name).matches()) {
            return "Project name can only contain letters, numbers, spaces, hyphens, and underscores";
        }
        return "";
    }

    /** {@code ValidateNewProject}. */
    public static String validateNew(String name, String framework) {
        String msg = validateName(name);
        if (!msg.isEmpty()) {
            return msg;
        }
        return VALID_FRAMEWORKS.contains(framework) ? "" : INVALID_FRAMEWORK;
    }
}
