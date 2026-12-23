package com.tracewayapp.traceway.symbolication.dart;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.symbolication.Fixtures;
import com.tracewayapp.traceway.symbolication.binary.BinaryException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class DartSymbolsTest {
    private static final String SMALLEST = Fixtures.DART + "dartaot-macos-arm64-dart3.10.1/";

    @ParameterizedTest
    @CsvSource({
        "dartaot-macos-arm64-dart2.19.6, app.debug.elf",
        "dartaot-macos-arm64-dart3.0.0, app.debug.elf",
        "dartaot-macos-arm64-dart3.10.1, app.debug.elf",
        "flutter-macos-arm64-dart3.10.1, app.darwin-arm64.symbols"
    })
    void resolvesTheTraceOfEveryRelease(String release, String symbols) throws Exception {
        String directory = Fixtures.DART + release + "/";
        ByteBuffer artifact = ByteBuffer.wrap(DartSymbols.build(Fixtures.bytes(directory + symbols)));
        assertTrue(DartSymbols.isValid(artifact));
        String raw = Fixtures.text(directory + "trace.txt");
        List<String> frames = DartTrace.parse(raw).orElseThrow().render(raw, artifact).lines()
                .filter(line -> line.startsWith("#")).map(line -> line.replaceFirst("^#\\d+\\s+", "")).toList();
        assertEquals(Fixtures.lines(Fixtures.text(directory + "expected.txt")), frames);
    }

    /** What Go answers an upload with. */
    @Test
    void namesWhatIsWrongWithAFile() {
        assertEquals("not an ELF file: cannot read ELF identifier 'EOF' in record at byte 0x0",
                assertThrows(BinaryException.class, () -> DartSymbols.buildId(new byte[8])).getMessage());
        assertEquals("not an ELF file: bad magic number '[0 0 0 0]' in record at byte 0x0",
                assertThrows(BinaryException.class, () -> DartSymbols.buildId(new byte[64])).getMessage());
    }

    /** An upload is anybody's file: damaged ones are refused or read in part, never anything else. */
    @Test
    void survivesDamagedFiles() {
        byte[] file = Fixtures.bytes(SMALLEST + "app.debug.elf");
        Random random = new Random(7);
        for (int i = 0; i < 300; i++) {
            byte[] damaged = i % 10 == 0 ? java.util.Arrays.copyOf(file, random.nextInt(file.length)) : file.clone();
            for (int change = 0; change < 1 + i % 8 && damaged.length > 0; change++) {
                int at = i % 3 == 0 ? random.nextInt(Math.min(damaged.length, 1024)) : random.nextInt(damaged.length);
                damaged[at] = (byte) random.nextInt();
            }
            try {
                assertTrue(DartSymbols.isValid(ByteBuffer.wrap(DartSymbols.build(damaged))));
            } catch (BinaryException e) {
                assertFalse(e.getMessage().isEmpty());
            }
        }
    }

    @Test
    void refusesOtherBytes() {
        for (byte[] data : new byte[][] {{}, "no".getBytes(), "TWDFxxxx".getBytes(), new byte[64]}) {
            assertFalse(DartSymbols.isValid(ByteBuffer.wrap(data)));
            assertEquals(List.of(), DartSymbols.lookup(ByteBuffer.wrap(data), new DartFrame(false, 1)));
        }
    }

    @ParameterizedTest
    @CsvSource(emptyValue = "", value = {
        "/Users/a/Documents/test-app/lib/main.dart, /test-app/lib/main.dart",
        "/Users/a/flutter/packages/flutter/lib/src/material/ink_well.dart, package:flutter/src/material/ink_well.dart",
        "/Users/x/.pub-cache/hosted/pub.dev/http-1.2.0/lib/src/client.dart, package:http/src/client.dart",
        "/Users/x/.pub-cache/hosted/pub.dev/foo_bar-1.0.0-beta.1/lib/a.dart, package:foo_bar/a.dart",
        "lib/ui/hooks.dart, lib/ui/hooks.dart",
        "third_party/dart/sdk/lib/async/zone.dart, third_party/dart/sdk/lib/async/zone.dart",
        "file:///private/tmp/dartfix/crash.dart, file:///private/tmp/dartfix/crash.dart",
        "dart:isolate-patch/isolate_patch.dart, dart:isolate-patch/isolate_patch.dart",
        "'', ''"
    })
    void shortensPaths(String path, String shortened) {
        assertEquals(shortened, DartPaths.shorten(path));
    }
}
