package com.tracewayapp.traceway.queries.promql.parser;

import java.util.List;

/** How the series of both sides of a binary operation are paired. */
public final class VectorMatching {
    public enum Cardinality {
        ONE_TO_ONE("one-to-one"), MANY_TO_ONE("many-to-one"), ONE_TO_MANY("one-to-many"), MANY_TO_MANY("many-to-many");

        private final String text;

        Cardinality(String text) {
            this.text = text;
        }

        @Override
        public String toString() {
            return text;
        }
    }

    public Cardinality cardinality = Cardinality.ONE_TO_ONE;
    /** The labels of {@code on} or {@code ignoring}. */
    public List<String> labels = List.of();
    public boolean on;
    /** The labels a {@code group_left} or {@code group_right} copies from the other side. */
    public List<String> include = List.of();
    /** The values that stand in for a missing series on either side, null for none. */
    public Double fillLeft;
    public Double fillRight;
}
