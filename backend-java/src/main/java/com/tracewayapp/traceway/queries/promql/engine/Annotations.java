package com.tracewayapp.traceway.queries.promql.engine;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The annotations of a query, each remark once. */
public final class Annotations {
    private final Map<String, Annotation> entries = new LinkedHashMap<>();

    /** Annotations as the warnings and infos of an answer. */
    public record Messages(List<String> warnings, List<String> infos) {}

    public void add(Annotation annotation) {
        entries.merge(annotation.key(), annotation, (earlier, added) -> added.merge(earlier));
    }

    void clear() {
        entries.clear();
    }

    void addAll(Annotations others) {
        others.entries.values().forEach(this::add);
    }

    /**
     * Adds what one step of a function noticed. Prometheus merges everything noticed so far into the result again after
     * each step, so the sample count in an annotation doubles with every step after the first; the message has to match.
     */
    void addStep(Annotations step) {
        Set<String> earlier = Set.copyOf(entries.keySet());
        addAll(step);
        for (String key : earlier) {
            entries.computeIfPresent(key, (k, annotation) -> annotation.merge(annotation));
        }
    }

    public Collection<Annotation> all() {
        return entries.values();
    }

    /** At most this many of each kind, with a line that counts the rest. */
    public Messages messages(String query, int maxWarnings, int maxInfos) {
        List<String> warnings = new ArrayList<>();
        List<String> infos = new ArrayList<>();
        for (Annotation annotation : entries.values()) {
            (annotation.isInfo() ? infos : warnings).add(annotation.message(query));
        }
        return new Messages(cut(warnings, maxWarnings, "warning"), cut(infos, maxInfos, "info"));
    }

    private static List<String> cut(List<String> messages, int max, String kind) {
        if (max == 0 || messages.size() <= max) {
            return messages;
        }
        List<String> kept = new ArrayList<>(messages.subList(0, max));
        kept.add(messages.size() - max + " more " + kind + " annotations omitted");
        return kept;
    }
}
