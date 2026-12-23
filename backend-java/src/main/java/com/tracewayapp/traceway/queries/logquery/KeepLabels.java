package com.tracewayapp.traceway.queries.logquery;

import java.util.List;

/** {@code | keep}. */
record KeepLabels(List<LabelItem> items) implements Stage {
    @Override
    public String apply(String line, long nanos, LineLabels labels) {
        labels.entries().entrySet().removeIf(label ->
            items.stream().noneMatch(item -> item.name().equals(label.getKey()) && item.matches(label.getValue().value())));
        return line;
    }
}
