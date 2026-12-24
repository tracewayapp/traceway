package com.tracewayapp.traceway.queries.tracequery;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.params.provider.Arguments;

/** Queries and what they should give, one pair a line, as the tables of Go's tests have them. */
final class Examples {
    private Examples() {}

    static List<String> lines(String resource) {
        try (InputStream in = Examples.class.getResourceAsStream(resource)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().filter(line -> !line.startsWith("#")).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Stream<Arguments> pairs(String resource) {
        return lines(resource).stream().map(line -> {
            int separator = line.lastIndexOf(" =>");
            return Arguments.of(line.substring(0, separator), line.substring(separator + 3).strip());
        });
    }
}
