package com.tracewayapp.traceway.models.telemetry.search;

/** A condition on a built-in field of a log or a span; every one of a search has to hold. */
public record FieldCondition<F extends SearchField>(F field, FieldOperator operator, Object value) {
    public FieldCondition<F> withValue(Object other) {
        return new FieldCondition<>(field, operator, other);
    }

    /** Whether it names the one value to keep. */
    public boolean selects(F wanted) {
        return field == wanted && operator == FieldOperator.IS;
    }
}
