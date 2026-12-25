package com.tracewayapp.traceway.services.setup;

import com.tracewayapp.traceway.dto.setup.PlannedProject;
import com.tracewayapp.traceway.dto.setup.SetupPlan;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.services.projects.ProjectBatch;
import com.tracewayapp.traceway.services.projects.ProjectValidation;
import com.tracewayapp.traceway.util.TextFormat;
import com.tracewayapp.traceway.util.UrlText;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** What a plan has to keep to. Mostly that no two tokens end up in the same variable of a file. */
final class SetupPlanRules {
    private static final String CONNECTION_STRING = "connectionString";
    private static final int MAX_FILE_LENGTH = 300;
    private static final int MAX_NAME_LENGTH = 100;
    private static final int MAX_INSTRUCTIONS_LENGTH = 2000;

    private static final Pattern ENV_VAR = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    /** A .properties file, such as Gradle's local.properties, also takes keys with dots. */
    private static final Pattern PROPERTIES_KEY = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)*");
    /** Bundlers put variables with these prefixes into the app that they ship. */
    private static final List<String> PUBLIC_PREFIXES = List.of("VITE_", "NEXT_PUBLIC_", "PUBLIC_", "REACT_APP_",
            "EXPO_PUBLIC_", "NUXT_PUBLIC_", "VUE_APP_", "GATSBY_");
    private static final Set<String> SOURCE_MAP_FRAMEWORKS = Set.of("react", "svelte", "vuejs", "jquery", "nextjs");
    private static final PlannedProject EMPTY = new PlannedProject("", "", "", "", "", "", "", "", null);

    /** @param serverUrl whether the server URL is written there instead of a token */
    private record Assignment(String file, String key, boolean serverUrl) {}

    private record Slot(String file, String key) {}

    private SetupPlanRules() {}

    /** The plan with its texts trimmed. Refuses one that breaks a rule with 422. */
    static SetupPlan checked(SetupPlan plan) {
        List<PlannedProject> projects = plan.projects();
        require(projects != null && !projects.isEmpty(), "At least one project is required");
        require(projects.size() <= ProjectBatch.MAX_PROJECTS, "At most 20 projects per plan");
        Set<String> names = new HashSet<>();
        Map<Slot, Boolean> written = new HashMap<>();
        List<PlannedProject> checked = new ArrayList<>(projects.size());
        for (PlannedProject planned : projects) {
            PlannedProject project = (planned == null ? EMPTY : planned).trimmed();
            String nameProblem = ProjectValidation.validateName(project.name());
            require(nameProblem.isEmpty(), nameProblem);
            require(names.add(project.name()), "Duplicate project name in plan: " + project.name());
            checkVariables(project);
            for (Assignment assignment : assignments(project)) {
                Slot slot = new Slot(UrlText.cleanPath(assignment.file()), assignment.key());
                Boolean urlBefore = written.put(slot, assignment.serverUrl());
                // Two projects may share the server URL variable of a file, but never a token variable.
                require(urlBefore == null || (urlBefore && assignment.serverUrl()),
                        "Conflicting environment variable assignments in " + assignment.file() + ": " + assignment.key());
            }
            checkTexts(project);
            checked.add(project);
        }
        return new SetupPlan(checked);
    }

    private static void checkVariables(PlannedProject project) {
        String uploadFile = project.uploadTokenEnvFile().isEmpty() ? project.envFile() : project.uploadTokenEnvFile();
        require(ProjectValidation.VALID_FRAMEWORKS.contains(project.framework()), ProjectValidation.INVALID_FRAMEWORK);
        require(fits(project.envFile(), MAX_FILE_LENGTH) && fits(project.uploadTokenEnvFile(), MAX_FILE_LENGTH),
                "envFile must be 300 characters or fewer");
        require(isKey(project.envVar(), project.envFile()), "envVar must be a valid environment variable name");
        require(isKey(project.urlEnvVar(), project.envFile()), "urlEnvVar must be a valid environment variable name");
        require(isKey(project.uploadTokenEnvVar(), uploadFile), "uploadTokenEnvVar must be a valid environment variable name");
        String uploadVariable = project.uploadTokenEnvVar().toUpperCase(Locale.ROOT);
        require(PUBLIC_PREFIXES.stream().noneMatch(uploadVariable::startsWith),
                "uploadTokenEnvVar must not have a public prefix such as VITE_ or NEXT_PUBLIC_: the upload token is a secret");
        require(project.envFile().isEmpty() || !project.envVar().isEmpty(), "envFile requires envVar");
        require(uploadVariable.isEmpty() || !uploadFile.isEmpty(), "uploadTokenEnvVar requires an uploadTokenEnvFile or envFile");
        // Without a file nothing is written, but a deployment still gets both names.
        require(!project.envFile().isEmpty() || project.urlEnvVar().isEmpty() || !project.urlEnvVar().equals(project.envVar())
                || !writesServerUrl(project), "urlEnvVar must differ from envVar");
    }

    private static void checkTexts(PlannedProject project) {
        require(fits(project.envVar(), MAX_NAME_LENGTH) && fits(project.urlEnvVar(), MAX_NAME_LENGTH)
                && fits(project.uploadTokenEnvVar(), MAX_NAME_LENGTH), "envVar must be 100 characters or fewer");
        require(Set.of("", "token", CONNECTION_STRING).contains(project.envFormat()),
                "envFormat must be \"token\" or \"connectionString\"");
        if (project.deployment() != null) {
            require(fits(project.deployment().platform(), MAX_NAME_LENGTH),
                    "deployment platform must be 100 characters or fewer");
            require(fits(project.deployment().instructions(), MAX_INSTRUCTIONS_LENGTH),
                    "deployment instructions must be 2000 characters or fewer");
        }
    }

    /** Everything that will be written, with the names the CLI fills in for what the plan leaves out. */
    private static List<Assignment> assignments(PlannedProject project) {
        List<Assignment> all = new ArrayList<>();
        if (!project.envFile().isEmpty() && !project.envVar().isEmpty()) {
            all.add(new Assignment(project.envFile(), project.envVar(), false));
            if (writesServerUrl(project)) {
                all.add(new Assignment(project.envFile(), urlKey(project), true));
            }
        }
        String uploadKey = project.uploadTokenEnvVar();
        String file = project.uploadTokenEnvFile().isEmpty() && !uploadKey.isEmpty() ? project.envFile()
                : project.uploadTokenEnvFile();
        if (!file.isEmpty()) {
            if (uploadKey.isEmpty()) {
                uploadKey = SOURCE_MAP_FRAMEWORKS.contains(project.framework()) ? "TRACEWAY_SOURCEMAP_TOKEN"
                        : "TRACEWAY_UPLOAD_TOKEN";
            }
            all.add(new Assignment(file, uploadKey, false));
            boolean dotted = isProperties(file) && project.envVar().contains(".");
            all.add(new Assignment(file, dotted ? urlKey(project) : "TRACEWAY_URL", true));
        }
        return all;
    }

    /** A connection string holds the URL already. */
    private static boolean writesServerUrl(PlannedProject project) {
        return !project.envFormat().equals(CONNECTION_STRING);
    }

    private static String urlKey(PlannedProject project) {
        String tokenKey = project.envVar();
        if (!project.urlEnvVar().isEmpty()) {
            return project.urlEnvVar();
        }
        if (tokenKey.endsWith("TOKEN")) {
            return tokenKey.substring(0, tokenKey.length() - 5) + "URL";
        }
        if (tokenKey.endsWith("token")) {
            return tokenKey.substring(0, tokenKey.length() - 5) + "url";
        }
        return tokenKey + (tokenKey.contains(".") ? ".url" : "_URL");
    }

    private static boolean isProperties(String file) {
        return file.toLowerCase(Locale.ROOT).endsWith(".properties");
    }

    private static boolean isKey(String key, String file) {
        return key.isEmpty() || (isProperties(file) ? PROPERTIES_KEY : ENV_VAR).matcher(key).matches();
    }

    private static boolean fits(String text, int length) {
        return TextFormat.runeCount(text) <= length;
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw ApiException.invalid(message);
        }
    }
}
