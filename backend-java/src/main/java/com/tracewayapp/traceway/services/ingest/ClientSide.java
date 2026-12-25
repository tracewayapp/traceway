package com.tracewayapp.traceway.services.ingest;

import com.tracewayapp.traceway.models.projects.Project;
import java.util.Set;

/**
 * Projects whose telemetry comes from end users' devices: their resource attributes describe a person's client, their
 * spans are never endpoints, and one address can stand for many senders.
 */
public final class ClientSide {
    private static final Set<String> FRAMEWORKS =
            Set.of("react", "svelte", "vuejs", "jquery", "react-native", "flutter", "ios", "android");

    private ClientSide() {}

    public static boolean is(Project project) {
        return project != null && FRAMEWORKS.contains(project.framework());
    }
}
