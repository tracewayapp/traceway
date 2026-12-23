package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.template.Template;
import com.tracewayapp.traceway.queries.template.TemplateException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** {@code | label_format}: labels renamed or rendered from others. */
record LabelFormat(List<Assignment> assignments, LogTemplates templates) implements Stage {
    /** @param text the label to rename, or the template's source; @param template null for a rename */
    record Assignment(String name, String text, Template template) {}

    @Override
    public boolean exposesLine() {
        return assignments.stream().anyMatch(a -> a.template != null && a.text.contains("__line__"));
    }

    @Override
    public String apply(String line, long nanos, LineLabels labels) {
        // Every assignment reads the labels as they were before the stage.
        Map<String, String> before = labels.values();
        Set<String> renamed = new HashSet<>();
        Set<String> written = new HashSet<>();
        for (Assignment assignment : assignments) {
            if (assignment.template == null) {
                String value = before.get(assignment.text);
                if (value != null) {
                    labels.replace(assignment.name, value);
                    written.add(assignment.name);
                    renamed.add(assignment.text);
                }
                continue;
            }
            try {
                labels.set(assignment.name, templates.render(assignment.template, line, nanos, before));
                written.add(assignment.name);
            } catch (TemplateException e) {
                labels.fail(LineError.TEMPLATE, e.getMessage());
            }
        }
        renamed.removeAll(written);
        renamed.forEach(labels::remove);
        return line;
    }
}
