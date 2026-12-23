package com.tracewayapp.traceway.queries.logquery;

/** {@code | unwrap}: the label a range aggregation takes its numbers from. */
record Unwrap(String label, Units units) {
    double value(LineLabels labels) {
        if (!labels.has(label)) {
            labels.fail(LineError.SAMPLE, "the label " + label + " is missing");
            return 0;
        }
        try {
            return units.convert(labels.get(label));
        } catch (RuntimeException e) {
            labels.fail(LineError.SAMPLE, e.getMessage());
            return 0;
        }
    }
}
