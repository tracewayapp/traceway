package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.http.GoUrl;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.projects.ProjectBatch;
import com.tracewayapp.traceway.projects.ProjectValidation;

import com.tracewayapp.traceway.util.GoFormat;
import com.tracewayapp.traceway.util.GoStrings;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * {@code models.SetupPlanPayload}: the projects a setup agent proposes and the files it will write their tokens to.
 * {@link #normalized()} applies the rules of {@code validateSetupPlanPayload}.
 */
record SetupPlan(List<PlannedProject> projects) {
    static final String CONNECTION_STRING = "connectionString";

    private static final Pattern ENV_VAR = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    /** A .properties file (Gradle's local.properties) also takes dotted keys, such as traceway.token. */
    private static final Pattern PROPERTIES_KEY = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)*");
    /** Bundlers put variables with these prefixes into the shipped app. */
    private static final List<String> PUBLIC_PREFIXES = List.of("VITE_", "NEXT_PUBLIC_", "PUBLIC_", "REACT_APP_",
            "EXPO_PUBLIC_", "NUXT_PUBLIC_", "VUE_APP_", "GATSBY_");
    private static final Set<String> SOURCE_MAP_FRAMEWORKS = Set.of("react", "svelte", "vuejs", "jquery", "nextjs");

    /** The plan breaks a rule; the message is the 422 answer. */
    static final class InvalidPlanException extends Exception {
        InvalidPlanException(String message) {
            super(message);
        }
    }

    /** {@code models.SetupPlanDeployment}. */
    record Deployment(String platform, String instructions) {}

    /**
     * {@code models.SetupPlanProject}.
     *
     * @param envVar    receives the project token, or the 1.x connection string when {@code envFormat} asks for it
     * @param urlEnvVar receives the server URL, written only for servers other than Traceway Cloud
     */
    record PlannedProject(String name, String framework, @OmitEmpty String envFile, @OmitEmpty String envVar,
                          @OmitEmpty String envFormat, @OmitEmpty String urlEnvVar, @OmitEmpty String uploadTokenEnvFile,
                          @OmitEmpty String uploadTokenEnvVar, @OmitEmpty Deployment deployment) {

        private static final PlannedProject EMPTY = new PlannedProject("", "", "", "", "", "", "", "", null);

        private boolean writesServerUrl() {
            return !envFormat.equals(CONNECTION_STRING);
        }

        private String uploadFile() {
            return uploadTokenEnvFile.isEmpty() ? envFile : uploadTokenEnvFile;
        }

        private String effectiveUrlKey() {
            if (!urlEnvVar.isEmpty()) {
                return urlEnvVar;
            }
            if (envVar.endsWith("TOKEN")) {
                return envVar.substring(0, envVar.length() - 5) + "URL";
            }
            if (envVar.endsWith("token")) {
                return envVar.substring(0, envVar.length() - 5) + "url";
            }
            return envVar.contains(".") ? envVar + ".url" : envVar + "_URL";
        }

        /** Every key that will be written, including the defaults the CLI fills in for what the plan leaves out. */
        private List<FileKey> fileKeys() {
            List<FileKey> keys = new ArrayList<>();
            if (!envFile.isEmpty() && !envVar.isEmpty()) {
                keys.add(new FileKey(envFile, envVar, false));
                if (writesServerUrl()) {
                    keys.add(new FileKey(envFile, effectiveUrlKey(), true));
                }
            }
            String file = uploadTokenEnvFile.isEmpty() && !uploadTokenEnvVar.isEmpty() ? envFile : uploadTokenEnvFile;
            if (!file.isEmpty()) {
                String key = uploadTokenEnvVar;
                if (key.isEmpty()) {
                    key = SOURCE_MAP_FRAMEWORKS.contains(framework) ? "TRACEWAY_SOURCEMAP_TOKEN" : "TRACEWAY_UPLOAD_TOKEN";
                }
                keys.add(new FileKey(file, key, false));
                keys.add(new FileKey(file, isProperties(file) && envVar.contains(".") ? effectiveUrlKey() : "TRACEWAY_URL", true));
            }
            return keys;
        }

        private PlannedProject trimmed() {
            Deployment d = deployment == null ? null
                    : new Deployment(GoStrings.trimSpace(deployment.platform()), GoStrings.trimSpace(deployment.instructions()));
            return new PlannedProject(GoStrings.trimSpace(name), framework, envFile, envVar, envFormat, urlEnvVar,
                    uploadTokenEnvFile, uploadTokenEnvVar, d);
        }

        private void check() throws InvalidPlanException {
            require(ProjectValidation.VALID_FRAMEWORKS.contains(framework), ProjectValidation.INVALID_FRAMEWORK);
            require(GoFormat.runeCount(envFile) <= 300 && GoFormat.runeCount(uploadTokenEnvFile) <= 300, "envFile must be 300 characters or fewer");
            require(validKey(envVar, envFile), "envVar must be a valid environment variable name");
            require(validKey(urlEnvVar, envFile), "urlEnvVar must be a valid environment variable name");
            require(validKey(uploadTokenEnvVar, uploadFile()), "uploadTokenEnvVar must be a valid environment variable name");
            String upper = uploadTokenEnvVar.toUpperCase(Locale.ROOT);
            require(PUBLIC_PREFIXES.stream().noneMatch(upper::startsWith),
                    "uploadTokenEnvVar must not have a public prefix such as VITE_ or NEXT_PUBLIC_: the upload token is a secret");
            require(envFile.isEmpty() || !envVar.isEmpty(), "envFile requires envVar");
            require(uploadTokenEnvVar.isEmpty() || !uploadFile().isEmpty(), "uploadTokenEnvVar requires an uploadTokenEnvFile or envFile");
            // Without an envFile no file key carries the pair, but a deployment still gets both names.
            require(!envFile.isEmpty() || urlEnvVar.isEmpty() || !urlEnvVar.equals(envVar) || !writesServerUrl(), "urlEnvVar must differ from envVar");
        }

        private void checkLengths() throws InvalidPlanException {
            require(GoFormat.runeCount(envVar) <= 100 && GoFormat.runeCount(urlEnvVar) <= 100 && GoFormat.runeCount(uploadTokenEnvVar) <= 100,
                    "envVar must be 100 characters or fewer");
            require(envFormat.isEmpty() || envFormat.equals("token") || envFormat.equals(CONNECTION_STRING),
                    "envFormat must be \"token\" or \"connectionString\"");
            if (deployment != null) {
                require(GoFormat.runeCount(deployment.platform()) <= 100, "deployment platform must be 100 characters or fewer");
                require(GoFormat.runeCount(deployment.instructions()) <= 2000, "deployment instructions must be 2000 characters or fewer");
            }
        }
    }

    private record FileKey(String file, String key, boolean serverUrl) {}

    private record Slot(String file, String key) {}

    /** The plan with names and deployment texts trimmed, once it passes every rule. */
    SetupPlan normalized() throws InvalidPlanException {
        require(projects != null && !projects.isEmpty(), "At least one project is required");
        require(projects.size() <= ProjectBatch.MAX_PROJECTS, "At most 20 projects per plan");
        Set<String> names = new HashSet<>();
        Map<Slot, Boolean> written = new HashMap<>();
        List<PlannedProject> cleaned = new ArrayList<>(projects.size());
        for (PlannedProject raw : projects) {
            PlannedProject p = (raw == null ? PlannedProject.EMPTY : raw).trimmed();
            String nameProblem = ProjectValidation.validateName(p.name());
            require(nameProblem.isEmpty(), nameProblem);
            require(names.add(p.name()), "Duplicate project name in plan: " + p.name());
            p.check();
            for (FileKey k : p.fileKeys()) {
                Boolean urlBefore = written.put(new Slot(GoUrl.cleanPath(k.file()), k.key()), k.serverUrl());
                // Two projects may share the server URL variable of a file, but never a token variable.
                require(urlBefore == null || (urlBefore && k.serverUrl()),
                        "Conflicting environment variable assignments in " + k.file() + ": " + k.key());
            }
            p.checkLengths();
            cleaned.add(p);
        }
        return new SetupPlan(cleaned);
    }

    private static boolean isProperties(String file) {
        return file.toLowerCase(Locale.ROOT).endsWith(".properties");
    }

    private static boolean validKey(String key, String file) {
        return key.isEmpty() || (isProperties(file) ? PROPERTIES_KEY : ENV_VAR).matcher(key).matches();
    }

    private static void require(boolean ok, String message) throws InvalidPlanException {
        if (!ok) {
            throw new InvalidPlanException(message);
        }
    }
}
