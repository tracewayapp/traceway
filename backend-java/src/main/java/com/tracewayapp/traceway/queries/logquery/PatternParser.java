package com.tracewayapp.traceway.queries.logquery;

/** {@code | pattern}. */
record PatternParser(LinePattern pattern) implements Stage {
    @Override
    public boolean exposesLine() {
        return true;
    }

    @Override
    public String apply(String line, long nanos, LineLabels labels) {
        pattern.extract(line, labels);
        return line;
    }
}
