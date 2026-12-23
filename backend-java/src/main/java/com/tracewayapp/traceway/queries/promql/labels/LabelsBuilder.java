package com.tracewayapp.traceway.queries.promql.labels;

import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/** Edits a label set. Setting a label to {@code ""} removes it, as an empty value is an absent label. */
public final class LabelsBuilder {
    private final List<Label> labels;

    public LabelsBuilder(Labels base) {
        labels = new ArrayList<>(base.size() + 2);
        for (Label label : base) {
            labels.add(label);
        }
    }

    public LabelsBuilder set(String name, String value) {
        int at = find(name);
        if (value.isEmpty()) {
            if (at >= 0) {
                labels.remove(at);
            }
        } else if (at >= 0) {
            labels.set(at, new Label(name, value));
        } else {
            labels.add(-at - 1, new Label(name, value));
        }
        return this;
    }

    public LabelsBuilder delete(String name) {
        return set(name, "");
    }

    public LabelsBuilder delete(Collection<String> names) {
        labels.removeIf(l -> names.contains(l.name()));
        return this;
    }

    public LabelsBuilder keep(Collection<String> names) {
        labels.removeIf(l -> !names.contains(l.name()));
        return this;
    }

    public String get(String name) {
        int at = find(name);
        return at >= 0 ? labels.get(at).value() : "";
    }

    public Labels build() {
        return labels.isEmpty() ? Labels.EMPTY : new Labels(labels.toArray(Label[]::new));
    }

    private int find(String name) {
        int low = 0;
        int high = labels.size() - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            int c = GoStrings.compare(labels.get(mid).name(), name);
            if (c == 0) {
                return mid;
            }
            if (c < 0) {
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        return -low - 1;
    }
}
