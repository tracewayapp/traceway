package com.tracewayapp.traceway.services.profiling;

import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.util.Strings;
import java.util.List;
import java.util.TreeSet;

/** The sample labels a project keeps. Each combination of values is a series of its own, so all others are dropped. */
public record LabelAllowlist(List<String> keys) {
    private static final String ENDPOINT = "endpoint";

    public static LabelAllowlist of(Project project) {
        return of(project == null ? null : project.profileLabelAllowlist());
    }

    static LabelAllowlist of(List<String> additional) {
        TreeSet<String> keys = new TreeSet<>();
        keys.add(ENDPOINT);
        if (additional != null) {
            additional.stream().map(Strings::trimSpace).filter(key -> !key.isEmpty()).forEach(keys::add);
        }
        return new LabelAllowlist(List.copyOf(keys));
    }

    public boolean allows(String key) {
        return keys.contains(key);
    }
}
