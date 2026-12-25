package com.tracewayapp.traceway.services.projects;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.services.contentflag.FlaggedTerms;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.TextFormat;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * The lists among the settings of a project, as they are stored: trimmed, without empty entries, and refused with 422 when an
 * entry breaks a rule. A list that is absent stays absent.
 */
final class ProjectSettings {
    private static final int MAX_HEALTHCHECK_PATHS = 50;
    private static final int MAX_HEALTHCHECK_PATH_LENGTH = 200;
    private static final int MAX_PROFILE_LABELS = 20;
    private static final int MAX_FLAGGED_TERMS = 200;
    private static final int MAX_LENGTH = 100;
    private static final Pattern PROFILE_LABEL = Pattern.compile("[a-zA-Z0-9._:-]+");
    /** Every profile has this label, so nobody has to allow it. */
    private static final String ENDPOINT_LABEL = "endpoint";

    private ProjectSettings() {}

    static @Nullable List<String> healthcheckPaths(@Nullable List<String> paths) {
        requireAtMost(MAX_HEALTHCHECK_PATHS, paths, "healthcheck paths");
        return cleaned(paths, ProjectSettings::healthcheckPath, false);
    }

    private static String healthcheckPath(String path) {
        require(TextFormat.runeCount(path) <= MAX_HEALTHCHECK_PATH_LENGTH, "Healthcheck paths must be at most 200 characters");
        String fixed = path.startsWith("*") ? path.substring(1) : path;
        fixed = fixed.endsWith("*") ? fixed.substring(0, fixed.length() - 1) : fixed;
        require(fixed.startsWith("/"), "Healthcheck paths must start with / (a leading or trailing * is allowed as a wildcard)");
        require(!fixed.contains("*"), "Wildcards are only allowed as a single leading or trailing *");
        require(!fixed.equals("/") || path.equals("/"), "Wildcard healthcheck paths need at least one character besides /");
        return path;
    }

    static @Nullable List<String> profileLabels(@Nullable List<String> labels) {
        requireAtMost(MAX_PROFILE_LABELS, labels, "profile label keys");
        return cleaned(labels, ProjectSettings::profileLabel, true);
    }

    private static String profileLabel(String label) {
        if (label.equalsIgnoreCase(ENDPOINT_LABEL)) {
            return "";
        }
        require(TextFormat.runeCount(label) <= MAX_LENGTH, "Profile label keys must be at most 100 characters");
        require(PROFILE_LABEL.matcher(label).matches(), "Profile label keys may only contain letters, numbers, and . _ : -");
        return label;
    }

    static @Nullable List<String> flaggedTerms(@Nullable List<String> terms) {
        requireAtMost(MAX_FLAGGED_TERMS, terms, "flagged terms");
        return cleaned(terms, ProjectSettings::flaggedTerm, true);
    }

    private static String flaggedTerm(String term) {
        String lower = Strings.toLower(term);
        require(TextFormat.runeCount(lower) <= MAX_LENGTH, "Flagged terms must be at most 100 characters");
        return lower;
    }

    static @Nullable List<String> flaggedLanguages(@Nullable List<String> languages) {
        return cleaned(languages, ProjectSettings::flaggedLanguage, true);
    }

    private static String flaggedLanguage(String language) {
        String lower = Strings.toLower(language);
        require(FlaggedTerms.languages().contains(lower), "Unknown flagged-term language pack: " + lower);
        return lower;
    }

    /** @param rule what becomes of an entry, {@code ""} to leave it out */
    private static @Nullable List<String> cleaned(@Nullable List<String> entries, UnaryOperator<String> rule, boolean distinct) {
        if (entries == null) {
            return null;
        }
        Stream<String> cleaned = entries.stream().map(entry -> entry == null ? "" : Strings.trimSpace(entry))
                .filter(entry -> !entry.isEmpty()).map(rule).filter(entry -> !entry.isEmpty());
        return (distinct ? cleaned.distinct() : cleaned).toList();
    }

    private static void requireAtMost(int limit, @Nullable List<String> entries, String what) {
        require(entries == null || entries.size() <= limit, "At most " + limit + " " + what + " are allowed");
    }

    private static void require(boolean kept, String problem) {
        if (!kept) {
            throw ApiException.invalid(problem);
        }
    }
}
