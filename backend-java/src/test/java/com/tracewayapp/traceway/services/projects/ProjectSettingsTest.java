package com.tracewayapp.traceway.services.projects;

import com.tracewayapp.traceway.error.ApiException;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ProjectSettingsTest {
    private static void refused(String message, Executable call) {
        ApiException refusal = assertThrows(ApiException.class, call);
        assertEquals(422, refusal.status());
        assertEquals(message, refusal.getMessage());
    }

    @Test
    void absentListsStayAbsentAndEmptyOnesEmpty() {
        assertNull(ProjectSettings.healthcheckPaths(null));
        assertEquals(List.of(), ProjectSettings.healthcheckPaths(List.of(" ", "")));
        assertNull(ProjectSettings.flaggedLanguages(null));
    }

    @Test
    void healthcheckPathsMayHaveOneWildcardAtAnEnd() {
        assertEquals(List.of("/health", "*/live", "/ready*", "/", "/health"),
                ProjectSettings.healthcheckPaths(List.of(" /health ", "*/live", "/ready*", "/", "/health")));
        refused("Healthcheck paths must start with / (a leading or trailing * is allowed as a wildcard)",
                () -> ProjectSettings.healthcheckPaths(List.of("health")));
        refused("Wildcards are only allowed as a single leading or trailing *",
                () -> ProjectSettings.healthcheckPaths(List.of("/a*b")));
        refused("Wildcard healthcheck paths need at least one character besides /",
                () -> ProjectSettings.healthcheckPaths(List.of("/*")));
        refused("At most 50 healthcheck paths are allowed",
                () -> ProjectSettings.healthcheckPaths(Collections.nCopies(51, "/health")));
    }

    @Test
    void profileLabelsAreKeptOnceAndNeverTheOneEveryProfileHas() {
        assertEquals(List.of("team", "k8s.pod"), ProjectSettings.profileLabels(List.of("team", "Endpoint", "k8s.pod", "team")));
        refused("Profile label keys may only contain letters, numbers, and . _ : -",
                () -> ProjectSettings.profileLabels(List.of("two words")));
    }

    @Test
    void flaggedTermsAndLanguagesAreLowerCase() {
        assertEquals(List.of("secret"), ProjectSettings.flaggedTerms(List.of("Secret", "SECRET")));
        assertEquals(List.of("de", "en"), ProjectSettings.flaggedLanguages(List.of("DE", "en", "de")));
        refused("Unknown flagged-term language pack: xx", () -> ProjectSettings.flaggedLanguages(List.of("xx")));
    }
}
