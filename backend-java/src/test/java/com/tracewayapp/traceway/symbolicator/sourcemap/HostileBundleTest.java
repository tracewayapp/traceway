package com.tracewayapp.traceway.symbolicator.sourcemap;

import com.tracewayapp.traceway.symbolicator.Frame;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/** Anyone with a source map token can upload these. The map has to work without them, and soon. */
class HostileBundleTest {
    private static final byte[] MAP = "{\"version\":3,\"sources\":[\"src/pay.ts\"],\"names\":[],\"mappings\":\"AAAA\"}"
            .getBytes(StandardCharsets.UTF_8);

    private static String nested(String open, String inner, String end, int times) {
        return open.repeat(times) + inner + end.repeat(times);
    }

    static Stream<Arguments> bundles() {
        return Stream.of(
                arguments("unicode escape", "`\\u{10FFFF}`;"),
                arguments("parentheses", nested("(", "1", ")", 20_000)),
                arguments("many parentheses", nested("(", "1", ")", 3_000_000)),
                arguments("for without a head", "{for}".repeat(220_000)),
                arguments("try without a block", "try;".repeat(1_100_000)),
                arguments("brackets", nested("[", "1", "]", 1_000_000)),
                arguments("blocks", nested("{", "", "}", 1_000_000)),
                arguments("objects", "x=" + nested("{a:", "1", "}", 1_000_000)),
                arguments("templates", nested("`${", "1", "}`", 1_000_000)),
                arguments("functions", nested("function a(){", "", "}", 1_000_000)),
                arguments("classes", "x=" + nested("class extends ", "a", "{}", 1_000_000)),
                arguments("arrows", "x=" + "a=>".repeat(1_000_000) + "1"),
                arguments("arrows in parameters", "x=" + nested("(a=", "1", ")=>1", 1_000_000)),
                arguments("arrows that end together", ("x=" + "a=>".repeat(5_000) + "1;").repeat(10)),
                arguments("unary operators", "x=" + "!".repeat(1_000_000) + "1"),
                arguments("ternaries", "x=" + "a?b:".repeat(1_000_000) + "1"),
                arguments("assignments", "a=".repeat(1_000_000) + "1"),
                arguments("else if", "if(a){}else ".repeat(1_000_000) + ";"),
                arguments("new", "x=" + "new ".repeat(1_000_000) + "a"),
                arguments("unclosed", "({[`${".repeat(1_000_000)),
                arguments("escapes without an end", "\\u{".repeat(1_000_000)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("bundles")
    @Timeout(20)
    void keepsItsMap(String name, String bundle) throws Exception {
        byte[] artifact = SourceMapArtifact.build(MAP, bundle.getBytes(StandardCharsets.UTF_8));
        assertEquals(Optional.of(new Frame("", "src/pay.ts", 1, 1)), SourceMapArtifact.lookup(ByteBuffer.wrap(artifact), 0, 0)
                .map(frame -> new Frame("", frame.file(), frame.line(), frame.column())));
    }
}
