package com.tracewayapp.traceway.queries.promql.parser;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The signature of a PromQL function. {@code variadic} is how many times the last argument may repeat beyond the first
 * (or be left out): 0 for a fixed number of arguments, -1 for no upper limit.
 */
public record Function(String name, List<ValueType> argTypes, int variadic, ValueType returnType, boolean experimental) {
    private static final Map<String, Function> ALL = new HashMap<>();

    static {
        function("abs", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("absent", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("absent_over_time", ValueType.VECTOR, 0, ValueType.MATRIX);
        function("acos", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("acosh", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("asin", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("asinh", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("atan", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("atanh", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("avg_over_time", ValueType.VECTOR, 0, ValueType.MATRIX);
        function("ceil", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("changes", ValueType.VECTOR, 0, ValueType.MATRIX);
        function("clamp", ValueType.VECTOR, 0, ValueType.VECTOR, ValueType.SCALAR, ValueType.SCALAR);
        function("clamp_max", ValueType.VECTOR, 0, ValueType.VECTOR, ValueType.SCALAR);
        function("clamp_min", ValueType.VECTOR, 0, ValueType.VECTOR, ValueType.SCALAR);
        function("cos", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("cosh", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("count_over_time", ValueType.VECTOR, 0, ValueType.MATRIX);
        function("day_of_month", ValueType.VECTOR, 1, ValueType.VECTOR);
        function("day_of_week", ValueType.VECTOR, 1, ValueType.VECTOR);
        function("day_of_year", ValueType.VECTOR, 1, ValueType.VECTOR);
        function("days_in_month", ValueType.VECTOR, 1, ValueType.VECTOR);
        function("deg", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("delta", ValueType.VECTOR, 0, ValueType.MATRIX);
        function("deriv", ValueType.VECTOR, 0, ValueType.MATRIX);
        experimental("double_exponential_smoothing", ValueType.VECTOR, 0, ValueType.MATRIX, ValueType.SCALAR, ValueType.SCALAR);
        experimental("end", ValueType.SCALAR, 0);
        function("exp", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("first_over_time", ValueType.VECTOR, 0, ValueType.MATRIX);
        function("floor", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("histogram_avg", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("histogram_count", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("histogram_fraction", ValueType.VECTOR, 0, ValueType.SCALAR, ValueType.SCALAR, ValueType.VECTOR);
        function("histogram_quantile", ValueType.VECTOR, 0, ValueType.SCALAR, ValueType.VECTOR);
        experimental("histogram_quantiles", ValueType.VECTOR, 9, ValueType.VECTOR, ValueType.STRING, ValueType.SCALAR, ValueType.SCALAR);
        function("histogram_stddev", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("histogram_stdvar", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("histogram_sum", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("hour", ValueType.VECTOR, 1, ValueType.VECTOR);
        function("idelta", ValueType.VECTOR, 0, ValueType.MATRIX);
        function("increase", ValueType.VECTOR, 0, ValueType.MATRIX);
        experimental("info", ValueType.VECTOR, 1, ValueType.VECTOR, ValueType.VECTOR);
        experimental("integral", ValueType.VECTOR, 1, ValueType.MATRIX, ValueType.SCALAR);
        function("irate", ValueType.VECTOR, 0, ValueType.MATRIX);
        function("label_join", ValueType.VECTOR, -1, ValueType.VECTOR, ValueType.STRING, ValueType.STRING, ValueType.STRING);
        function("label_replace", ValueType.VECTOR, 0, ValueType.VECTOR, ValueType.STRING, ValueType.STRING, ValueType.STRING, ValueType.STRING);
        function("last_over_time", ValueType.VECTOR, 0, ValueType.MATRIX);
        function("ln", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("log10", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("log2", ValueType.VECTOR, 0, ValueType.VECTOR);
        experimental("mad_over_time", ValueType.VECTOR, 0, ValueType.MATRIX);
        experimental("max_of", ValueType.SCALAR, 0, ValueType.SCALAR, ValueType.SCALAR);
        function("max_over_time", ValueType.VECTOR, 0, ValueType.MATRIX);
        experimental("min_of", ValueType.SCALAR, 0, ValueType.SCALAR, ValueType.SCALAR);
        function("min_over_time", ValueType.VECTOR, 0, ValueType.MATRIX);
        function("minute", ValueType.VECTOR, 1, ValueType.VECTOR);
        function("month", ValueType.VECTOR, 1, ValueType.VECTOR);
        function("pi", ValueType.SCALAR, 0);
        function("predict_linear", ValueType.VECTOR, 0, ValueType.MATRIX, ValueType.SCALAR);
        function("present_over_time", ValueType.VECTOR, 0, ValueType.MATRIX);
        function("quantile_over_time", ValueType.VECTOR, 0, ValueType.SCALAR, ValueType.MATRIX);
        function("rad", ValueType.VECTOR, 0, ValueType.VECTOR);
        experimental("range", ValueType.SCALAR, 0);
        function("rate", ValueType.VECTOR, 0, ValueType.MATRIX);
        function("resets", ValueType.VECTOR, 0, ValueType.MATRIX);
        function("round", ValueType.VECTOR, 1, ValueType.VECTOR, ValueType.SCALAR);
        function("scalar", ValueType.SCALAR, 0, ValueType.VECTOR);
        function("sgn", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("sin", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("sinh", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("sort", ValueType.VECTOR, 0, ValueType.VECTOR);
        experimental("sort_by_label", ValueType.VECTOR, -1, ValueType.VECTOR, ValueType.STRING);
        experimental("sort_by_label_desc", ValueType.VECTOR, -1, ValueType.VECTOR, ValueType.STRING);
        function("sort_desc", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("sqrt", ValueType.VECTOR, 0, ValueType.VECTOR);
        experimental("start", ValueType.SCALAR, 0);
        experimental("start_timestamp", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("stddev_over_time", ValueType.VECTOR, 0, ValueType.MATRIX);
        function("stdvar_over_time", ValueType.VECTOR, 0, ValueType.MATRIX);
        experimental("step", ValueType.SCALAR, 0);
        function("sum_over_time", ValueType.VECTOR, 0, ValueType.MATRIX);
        function("tan", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("tanh", ValueType.VECTOR, 0, ValueType.VECTOR);
        function("time", ValueType.SCALAR, 0);
        function("timestamp", ValueType.VECTOR, 0, ValueType.VECTOR);
        experimental("ts_of_first_over_time", ValueType.VECTOR, 0, ValueType.MATRIX);
        experimental("ts_of_last_over_time", ValueType.VECTOR, 0, ValueType.MATRIX);
        experimental("ts_of_max_over_time", ValueType.VECTOR, 0, ValueType.MATRIX);
        experimental("ts_of_min_over_time", ValueType.VECTOR, 0, ValueType.MATRIX);
        function("vector", ValueType.VECTOR, 0, ValueType.SCALAR);
        function("year", ValueType.VECTOR, 1, ValueType.VECTOR);
    }

    private static void function(String name, ValueType returnType, int variadic, ValueType... argTypes) {
        ALL.put(name, new Function(name, List.of(argTypes), variadic, returnType, false));
    }

    private static void experimental(String name, ValueType returnType, int variadic, ValueType... argTypes) {
        ALL.put(name, new Function(name, List.of(argTypes), variadic, returnType, true));
    }

    /** Null when PromQL has no such function. */
    public static Function find(String name) {
        return ALL.get(name);
    }
}
