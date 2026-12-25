package com.tracewayapp.traceway.services.ingest;

import com.tracewayapp.traceway.config.Env;

/** Whole-number settings read straight from the environment: a value that is unset, malformed or too small is the default. */
public final class EnvNumber {
    private EnvNumber() {}

    public static int positive(String name, int defaultValue) {
        return atLeast(name, 1, defaultValue);
    }

    public static int notNegative(String name, int defaultValue) {
        return atLeast(name, 0, defaultValue);
    }

    private static int atLeast(String name, int minimum, int defaultValue) {
        try {
            long value = Long.parseLong(Env.get(name));
            return value < minimum ? defaultValue : (int) Math.min(value, Integer.MAX_VALUE);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
