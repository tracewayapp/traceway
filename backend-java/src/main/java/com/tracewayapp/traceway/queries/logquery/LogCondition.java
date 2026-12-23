package com.tracewayapp.traceway.queries.logquery;

import java.util.ArrayList;
import java.util.List;

/** Keeps the lines whose field is one of the values, or none of them when negated. An empty value is the field's absence. */
public record LogCondition(LogField field, List<String> values, boolean negated) {
    /** The values the column holds for these labels: a line without a service is labelled unknown_service. */
    List<Object> stored() {
        List<Object> stored = new ArrayList<>();
        for (String value : values) {
            switch (field.kind()) {
                case SERVICE -> {
                    if (value.equals(LineLabels.UNKNOWN_SERVICE)) {
                        stored.add("");
                    }
                    if (!value.isEmpty()) {
                        stored.add(value);
                    }
                }
                case LEVEL -> stored.add(LogLevel.LABELS.indexOf(value));
                case ATTRIBUTE -> stored.add(value);
            }
        }
        return stored;
    }
}
