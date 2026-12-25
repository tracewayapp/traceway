package com.tracewayapp.traceway.config;

import com.tracewayapp.traceway.util.Strings;
import java.time.Duration;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * Environment variables as the settings want them. One that is not set, or that makes no sense, has the default: a typo must
 * not keep the server from starting.
 *
 * @param source answers {@code ""} for a variable that is not set
 */
record Variables(UnaryOperator<String> source) {
    private static final int SHORTEST_POLL_SECONDS = 5;
    private static final int MAX_MEGABYTES = 1 << 20;

    String text(String name) {
        return source.apply(name);
    }

    String text(String name, String fallback) {
        String value = text(name);
        return value.isEmpty() ? fallback : value;
    }

    /** Only {@code true} turns it on. */
    boolean isTrue(String name) {
        return text(name).equals("true");
    }

    /** Every spelling of true turns it on, such as {@code 1}. */
    boolean isOn(String name) {
        return Strings.parseBool(text(name).trim());
    }

    /** @param least a smaller number makes no sense */
    int number(String name, int least, int fallback) {
        try {
            int number = Integer.parseInt(text(name).trim());
            return number < least ? fallback : number;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    Duration poll(String name, int defaultSeconds) {
        return Duration.ofSeconds(number(name, SHORTEST_POLL_SECONDS, defaultSeconds));
    }

    /** A size that is given in megabytes, in bytes. */
    long megabytes(String name, int fallback) {
        int megabytes = number(name, 1, fallback);
        return (megabytes > MAX_MEGABYTES ? fallback : megabytes) * 1024L * 1024;
    }

    /** What is between commas. */
    List<String> list(String name, String fallback) {
        return Stream.of(text(name, fallback).split(",")).map(String::trim).filter(item -> !item.isEmpty()).toList();
    }
}
