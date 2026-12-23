package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.parser.ValueType;
import java.util.List;

/** The result of a query. */
public sealed interface QueryValue {
    ValueType type();

    record Scalar(long time, double value) implements QueryValue {
        @Override
        public ValueType type() {
            return ValueType.SCALAR;
        }
    }

    record Text(long time, String value) implements QueryValue {
        @Override
        public ValueType type() {
            return ValueType.STRING;
        }
    }

    record Vector(List<Sample> samples) implements QueryValue {
        @Override
        public ValueType type() {
            return ValueType.VECTOR;
        }
    }

    record Matrix(List<Series> series) implements QueryValue {
        @Override
        public ValueType type() {
            return ValueType.MATRIX;
        }
    }
}
