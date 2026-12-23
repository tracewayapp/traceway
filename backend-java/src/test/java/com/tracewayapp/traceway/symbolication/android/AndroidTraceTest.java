package com.tracewayapp.traceway.symbolication.android;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.symbolication.Fixtures;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class AndroidTraceTest {
    private static final String MAPPING = """
            # compiler: R8
            com.example.Foo -> a.a:
            # {"id":"sourceFile","fileName":"Foo.kt"}
                int $r8$clinit -> a
                # {"id":"com.android.tools.r8.synthesized"}
                1:1:void <init>():8:8 -> <init>
                1:1:void crashKotlin():33:33 -> a
                2:2:double com.example.Bar.checkout(double[]):15:15 -> a
                2:2:void run():40:40 -> a
                3:3:double com.example.Bar.applyTax(double):10 -> a
                5:9:void loop():50:54 -> a
                void render() -> b
            com.example.Removed -> R8$$REMOVED$$CLASS$$0:
            # {"id":"sourceFile","fileName":"Removed.kt"}
                1:1:void a.MainActivity$$ExternalSyntheticLambda0.onClick(android.view.View):0 -> onClick
                # {"id":"com.android.tools.r8.synthesized"}
                1:1:void onCreate$lambda$4$lambda$3():22:22 -> onClick
                1:1:void onClick(android.view.View):0 -> onClick
                # {"id":"com.android.tools.r8.synthesized"}
            """;

    private static ByteBuffer artifact(String mapping) {
        ByteBuffer artifact = ByteBuffer.wrap(R8Artifact.build(mapping.getBytes(StandardCharsets.UTF_8)));
        assertTrue(R8Artifact.isValid(artifact));
        return artifact;
    }

    @ParameterizedTest
    @ValueSource(strings = {"r8", "r8-app"})
    void retracesLikeR8(String name) {
        String directory = Fixtures.ANDROID + name + "/";
        assertEquals(Fixtures.lines(Fixtures.text(directory + "expected.txt")), Fixtures.lines(AndroidTrace.retrace(
                artifact(Fixtures.text(directory + "mapping.txt")), Fixtures.text(directory + "obfuscated.txt"))));
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '`', delimiter = '|', value = {
        "at a.a.a(SourceFile:1) | at com.example.Foo.crashKotlin(Foo.kt:33)",
        "at a.a.a(SourceFile:3) | at com.example.Bar.applyTax(Bar.java:10)",
        "at a.a.a(SourceFile:7) | at com.example.Foo.loop(Foo.kt:52)",
        "at a.a.a(SourceFile:99) | at com.example.Foo.a(Foo.kt:99)",
        "at a.a.b(Unknown Source) | at com.example.Foo.render(Foo.kt:0)",
        "at a.a.missing(Unknown Source) | at com.example.Foo.missing(Foo.kt)",
        "at R8$$REMOVED$$CLASS$$0.onClick(P:1) | at com.example.Removed.onCreate$lambda$4$lambda$3(Removed.kt:22)",
        "at other.Name.a(Name.java:4) | at other.Name.a(Name.java:4)",
        "Caused by: a.a: gone, not a.ab | Caused by: com.example.Foo: gone, not a.ab"
    })
    void resolvesLines(String line, String resolved) {
        assertEquals(resolved + "\n", AndroidTrace.retrace(artifact(MAPPING), line));
    }

    @Test
    void showsInlinedMethodsAsFramesOfTheirOwn() {
        assertEquals("\tat com.example.Bar.checkout(Bar.java:15)\n\tat com.example.Foo.run(Foo.kt:40)\n",
                AndroidTrace.retrace(artifact(MAPPING), "\tat a.a.a(SourceFile:2)"));
    }

    @Test
    void stopsAtFiftyFrames() {
        String[] lines = AndroidTrace.retrace(artifact(MAPPING), "at a.a.a(S:1)\n".repeat(60)).split("\n");
        assertEquals(60, lines.length);
        assertEquals("at com.example.Foo.crashKotlin(Foo.kt:33)", lines[49]);
        assertFalse(lines[50].contains("crashKotlin"));
    }

    @Test
    void refusesOtherBytes() {
        assertFalse(R8Artifact.isValid(ByteBuffer.wrap("not a flat mapping".getBytes())));
        assertFalse(R8Artifact.isValid(ByteBuffer.allocate(0)));
    }
}
