package com.tracewayapp.traceway.symbolication.sourcemap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.symbolication.Fixtures;
import com.tracewayapp.traceway.symbolication.Frame;
import com.tracewayapp.traceway.symbolication.flat.FlatWriter;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class SourceMapArtifactTest {
    private static ByteBuffer build(String map, byte[] bundle) throws SourceMapException {
        ByteBuffer artifact = ByteBuffer.wrap(SourceMapArtifact.build(map.getBytes(StandardCharsets.UTF_8), bundle));
        assertTrue(SourceMapArtifact.isValid(artifact));
        return artifact;
    }

    /** The cases of Sentry's symbolic that the Go resolver is held to. Lines and columns start at 0. */
    @ParameterizedTest
    @CsvSource(nullValues = "-", emptyValue = "", value = {
        "inlining/module.js, inlining/module.js.map, 0, 62, ../src/app.js, 2, 29, ''",
        "inlining/module.js, inlining/module.js.map, 0, 46, ../src/bar.js, 3, 2, bar",
        "inlining/module.js, inlining/module.js.map, 0, 33, ../src/foo.js, 1, 8, ''",
        "simple/minified.js, simple/minified.js.map, 0, 10, tests/fixtures/simple/original.js, 1, 9, abcd",
        "preact.module.js, preact.module.js.map, 0, 49, ../src/constants.js, 2, 34, ''",
        "preact.module.js, preact.module.js.map, 0, 132, ../src/util.js, 11, 22, assign",
        "preact.module.js, preact.module.js.map, 0, 481, ../src/create-element.js, 39, 8, createElement",
        "preact.module.js, preact.module.js.map, 0, 9779, ../src/component.js, 181, 4, ''",
        "preact.module.js, preact.module.js.map, 0, 9794, ../src/create-context.js, 2, 11, ''",
        "nofiles.js, nofiles.js.map, 0, 38, '', 2, 8, add",
        "-, hermes-metro/react-native-hermes.map, 0, 11939, module.js, 1, 10, ''",
        "-, hermes-metro/react-native-hermes.map, 0, 11857, input.js, 2, 0, ''",
        "hermes-metro/react-native-metro.js, hermes-metro/react-native-metro.js.map, 6, 100, module.js, 1, 10, ''",
        "hermes-metro/react-native-metro.js, hermes-metro/react-native-metro.js.map, 5, 43, input.js, 2, 0, ''",
        "webpack/bundle.js, webpack/bundle.js.map, 0, 84, webpack:///./foo.js, 1, 8, ''",
        "webpack/bundle.js, webpack/bundle.js.map, 0, 43, webpack:///./bar.js, 1, 2, ''",
    })
    void resolvesLikeSymbolic(String bundle, String map, int line, int column, String file, int sourceLine,
            int sourceColumn, String function) throws Exception {
        ByteBuffer artifact = build(Fixtures.text(Fixtures.JS + map),
                bundle == null ? new byte[0] : Fixtures.bytes(Fixtures.JS + bundle));
        assertEquals(Optional.of(new Frame(function, file, sourceLine + 1, sourceColumn + 1)),
                SourceMapArtifact.lookup(artifact, line, column));
    }

    @Test
    void findsNothingOnALineWithoutMappings() throws Exception {
        ByteBuffer artifact = build(Fixtures.text(Fixtures.JS + "inlining/module.js.map"),
                Fixtures.bytes(Fixtures.JS + "inlining/module.js"));
        assertEquals(Optional.empty(), SourceMapArtifact.lookup(artifact, 1, 17));
    }

    @Test
    void anEmptyMapIsAnArtifactWithoutMappings() throws Exception {
        ByteBuffer artifact = build("{\"version\":3,\"sources\":[],\"names\":[],\"mappings\":\"\"}", new byte[0]);
        assertEquals(Optional.empty(), SourceMapArtifact.lookup(artifact, 0, 0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{", "[]", "{\"version\":3,\"mappings\":\"!\",\"sources\":[\"a\"]}"})
    void refusesWhatIsNotAMap(String map) {
        assertThrows(SourceMapException.class, () -> build(map, new byte[0]));
    }

    @Test
    void refusesOtherBytes() {
        for (byte[] data : new byte[][] {{}, "TWSM".getBytes(StandardCharsets.UTF_8),
                new FlatWriter(8).magic("XXXX").bytes(new byte[20]).toByteArray(),
                new FlatWriter(8).magic("TWSM").int32(255).bytes(new byte[16]).toByteArray(),
                new FlatWriter(8).magic("TWSM").int32(1).int32(0xFFFFFF).bytes(new byte[12]).toByteArray()}) {
            assertFalse(SourceMapArtifact.isValid(ByteBuffer.wrap(data)));
            assertEquals(Optional.empty(), SourceMapArtifact.lookup(ByteBuffer.wrap(data), 0, 0));
        }
    }

    /** One mapping at 0:0 to line 1, column 1 of a file and function given by their numbers. */
    private static ByteBuffer artifact(int file, int function) {
        FlatWriter.Strings files = new FlatWriter.Strings();
        files.intern("a.js");
        FlatWriter.Strings functions = new FlatWriter.Strings();
        functions.intern("fn");
        return ByteBuffer.wrap(new FlatWriter(64).magic("TWSM").int32(1).int32(1).int32(1).int32(1).int32(0)
                .int32(0).int32(0).int32(1).int32(1).int32(file).int32(function).strings(files).strings(functions)
                .toByteArray());
    }

    @Test
    void survivesNumbersThatPointNowhere() {
        assertEquals(Optional.of(new Frame("fn", "a.js", 1, 1)), SourceMapArtifact.lookup(artifact(0, 0), 0, 0));
        assertEquals(Optional.of(new Frame("", "a.js", 1, 1)), SourceMapArtifact.lookup(artifact(0, 7), 0, 0));
        assertEquals(Optional.empty(), SourceMapArtifact.lookup(artifact(5, 0), 0, 0));
        assertEquals(Optional.empty(), SourceMapArtifact.lookup(artifact(-1, -1), 0, 0));
    }
}
