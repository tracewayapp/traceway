package com.tracewayapp.traceway.queries.template;

/** The Go types a template can hold, by the names its error messages use. */
public enum Type {
    STRING("string"), BOOL("bool"), INT("int"), INT64("int64"), UINT8("uint8"), FLOAT64("float64"),
    COMPLEX128("complex128"), TIME("time.Time"), DURATION("time.Duration"), MONTH("time.Month"),
    WEEKDAY("time.Weekday"), LOCATION("*time.Location"), MAP("map[string]string"),
            /** Only for parameters: any value, given as it is. */
            ANY("interface {}"),
            /** Only for parameters: any value of a function that is part of the template language. */
            REFLECT("reflect.Value");

    private final String text;

    Type(String text) {
        this.text = text;
    }

    boolean isSigned() {
        return this == INT || this == INT64 || this == DURATION || this == MONTH || this == WEEKDAY;
    }

    boolean isInteger() {
        return isSigned() || this == UINT8;
    }

    boolean takesAnything() {
        return this == ANY || this == REFLECT;
    }

    boolean canBeNil() {
        return takesAnything() || this == MAP || this == LOCATION;
    }

    @Override
    public String toString() {
        return text;
    }
}
