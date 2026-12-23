package com.tracewayapp.traceway.queries.logquery;

import java.util.List;

/** {@code | drop}. */
record DropLabels(List<LabelItem> items) implements Stage {
    @Override
    public String apply(String line, long nanos, LineLabels labels) {
        for (LabelItem item : items) {
            if (item.matches(labels.get(item.name()))) {
                labels.remove(item.name());
            }
        }
        return line;
    }
}
