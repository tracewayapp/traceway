package com.tracewayapp.traceway.models.telemetry.search;

import java.util.Arrays;
import java.util.Optional;

/** How a condition on a built-in field compares, with the symbol the requests write it as. */
public enum FieldOperator {
    IS("="),
    IS_NOT("!="),
    CONTAINS("~="),
    DOES_NOT_CONTAIN("!~=");

    private final String symbol;

    FieldOperator(String symbol) {
        this.symbol = symbol;
    }

    /** Left out it is {@link #IS}; empty for a symbol there is none for. */
    public static Optional<FieldOperator> of(String symbol) {
        return symbol.isEmpty() ? Optional.of(IS)
                : Arrays.stream(values()).filter(operator -> operator.symbol.equals(symbol)).findFirst();
    }

    /** Whether it names what to leave out rather than what to keep. */
    public boolean excludes() {
        return this == IS_NOT || this == DOES_NOT_CONTAIN;
    }

    /** Whether it looks for a part of the text, in any case. */
    public boolean isSubstring() {
        return this == CONTAINS || this == DOES_NOT_CONTAIN;
    }
}
