package com.tracewayapp.traceway.symbolicator.sourcemap.js;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.symbolicator.Fixtures;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class FunctionScannerTest {
    private static @Nullable FunctionRanges scan(String script) {
        return FunctionScanner.scan(script.getBytes(StandardCharsets.UTF_8));
    }

    /** The list the Go and the Rust server check too: a script and the functions in it, or null when it cannot be read. */
    static Stream<Arguments> scripts() {
        JsonNode list = Json.tree(Fixtures.bytes("symbolicator/sourcemap/scopes/testdata/scopes.json"));
        return IntStream.range(0, list.size())
                .mapToObj(i -> Arguments.of(list.get(i).get(0).asString(), list.get(i).get(1).toString()));
    }

    @ParameterizedTest
    @MethodSource("scripts")
    void findsTheFunctions(String script, String expected) {
        FunctionRanges ranges = scan(script);
        List<List<Integer>> found = ranges == null ? null : IntStream.range(0, ranges.count())
                .mapToObj(i -> List.of(ranges.start(i), ranges.end(i), ranges.name(i))).toList();
        assertEquals(expected, Json.encodeString(found));
    }

    private static String nested(int times) {
        return "(".repeat(times) + "1" + ")".repeat(times);
    }

    @Test
    void refusesWhatNestsTooDeep() {
        assertNotNull(scan(nested(FunctionScanner.MAX_DEPTH - 1)));
        assertNull(scan(nested(FunctionScanner.MAX_DEPTH)));
        assertNull(scan("x=>".repeat(FunctionScanner.MAX_DEPTH) + "1"));
    }

    @Test
    void refusesWhatIsNotUtf8() {
        byte[] script = "function a(){}//\377".getBytes(StandardCharsets.ISO_8859_1);
        assertEquals(0, FunctionScopes.read(script).count());
        assertEquals(2, FunctionScopes.read("function a(){}//".getBytes(StandardCharsets.UTF_8)).count());
    }

    /** One line per change: where it is, and where the name of the function is from there on. */
    private static List<String> changes(String script) {
        FunctionScopes scopes = FunctionScopes.read(script.getBytes(StandardCharsets.UTF_8));
        return IntStream.range(0, scopes.count()).mapToObj(i -> scopes.line(i) + ":" + scopes.column(i)
                + (scopes.isNamed(i) ? " " + scopes.nameLine(i) + ":" + scopes.nameColumn(i) : "")).toList();
    }

    @Test
    void theInnermostFunctionNamesThePosition() {
        assertEquals(List.of("0:0 0:9", "0:14 0:23", "0:28 0:9", "0:29"), changes("function a(){ function b(){}}"));
        assertEquals(List.of("0:2 0:2", "0:5 0:5", "0:9"), changes("x=a=>b=>1;"));
    }

    @Test
    void columnsCountUtf16() {
        assertEquals(List.of("1:5 1:5", "1:9"), changes("//é\n'𝒳';a=>1"));
    }
}
