package com.tracewayapp.traceway.queries.logquery;

import java.util.regex.Pattern;

/** {@code | decolorize}: the line without ANSI escape sequences. */
record Decolorize() implements Stage {
    private static final Pattern SEQUENCE = Pattern.compile("\u001b\\[[0-9;?]*[ -/]*[@-~]");

    @Override
    public String apply(String line, long nanos, LineLabels labels) {
        return line.indexOf('\u001b') < 0 ? line : SEQUENCE.matcher(line).replaceAll("");
    }
}
