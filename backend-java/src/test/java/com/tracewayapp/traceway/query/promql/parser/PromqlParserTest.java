package com.tracewayapp.traceway.query.promql.parser;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Holds the parser to what Prometheus' own parser says about every query of Prometheus' tests (parser.jsonl). */
class PromqlParserTest {
    @Test
    void agreesWithPrometheus() throws IOException {
        ObjectMapper json = new ObjectMapper();
        List<String> failures = new ArrayList<>();
        int cases = 0;
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                getClass().getResourceAsStream("parser.jsonl"), StandardCharsets.UTF_8))) {
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                JsonNode expected = json.readTree(line);
                cases++;
                String wanted = expected.has("error") ? expected.get("error").asString("")
                    : expected.get("text").asString("") + "\n" + expected.path("pretty").asString("") + "\n"
                        + expected.get("type").asString("") + " " + expected.get("start") + "-" + expected.get("end");
                String got = parse(expected.get("query").asString(""), expected.get("all").asBoolean());
                if (!wanted.equals(got)) {
                    failures.add(expected.get("query") + " all=" + expected.get("all") + "\n  want " + wanted + "\n  got  " + got);
                }
            }
        }
        assertEquals(0, failures.size(), () -> failures.size() + " failures:\n" + String.join("\n", failures.subList(0, Math.min(25, failures.size()))));
        assertTrue(cases > 2600);
    }

    private static String parse(String query, boolean all) {
        try {
            Expr expr = PromqlParser.parse(query, all ? ParserOptions.ALL : ParserOptions.DEFAULT);
            return expr + "\n" + expr.pretty() + "\n" + expr.type() + " " + expr.range().start() + "-" + expr.range().end();
        } catch (ParseException e) {
            return e.getMessage();
        }
    }
}
