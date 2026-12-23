package com.tracewayapp.traceway.util;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The vectors were printed by Go 1.27 on amd64: function, arguments, bits of the result. */
class GoMathTest {
    @Test
    void agreesWithGoToTheLastBit() throws IOException {
        String extra = System.getProperty("gomath.vectors");
        List<String> lines = extra != null ? Files.readAllLines(Path.of(extra)) : List.of(new String(
                GoMathTest.class.getResourceAsStream("/go/math.txt").readAllBytes(), StandardCharsets.UTF_8).split("\n"));
        assertTrue(lines.size() > 500);
        for (String line : lines) {
            String[] parts = line.split(" ");
            double x = Double.parseDouble(parts[1]);
            double result = switch (parts[0]) {
                case "pow" -> GoMath.pow(x, Double.parseDouble(parts[2]));
                case "log" -> GoMath.log(x);
                default -> GoMath.exp(x);
            };
            assertEquals(Double.longBitsToDouble(Long.parseUnsignedLong(parts[3], 16)), result, line);
        }
    }
}
