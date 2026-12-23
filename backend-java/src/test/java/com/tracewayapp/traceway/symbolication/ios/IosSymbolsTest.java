package com.tracewayapp.traceway.symbolication.ios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.symbolication.Fixtures;
import com.tracewayapp.traceway.symbolication.Frame;
import com.tracewayapp.traceway.symbolication.binary.BinaryException;
import com.tracewayapp.traceway.symbolication.ios.IosTrace.IosFrame;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class IosSymbolsTest {
    private static final String UUID = "2dd71042118432be8f92dd4e3d3fe24a";
    private static final String FAT_ARM64 = "3185fc2b69b738638f132803dac76198";
    private static final String FAT_ARM64E = "7b1d8aee3ed8339e88b1595d0f815ffe";

    private static ByteBuffer build(String file, String uuid) throws BinaryException {
        ByteBuffer artifact = ByteBuffer.wrap(IosSymbols.build(Fixtures.bytes(Fixtures.IOS + file), uuid, "arm64"));
        assertTrue(IosSymbols.isValid(artifact));
        return artifact;
    }

    @Test
    void resolvesOffsets() throws Exception {
        ByteBuffer artifact = build("sample.dsym", UUID);
        assertEquals(new Frame("leaf", "sample.c", 7, 18), IosSymbols.lookup(artifact, 0x460).getFirst());
        assertEquals(new Frame("compute", "sample.c", 14, 0), IosSymbols.lookup(artifact, 0x478).getFirst());
        assertEquals(new Frame("main", "sample.c", 18, 0), IosSymbols.lookup(artifact, 0x494).getFirst());
    }

    @Test
    void listsInlinedFunctionsInnermostFirst() throws Exception {
        List<String> functions = IosSymbols.lookup(build("sample.dsym", UUID), 0x47c).stream().map(Frame::function).toList();
        assertEquals("inlined_helper", functions.getFirst());
        assertEquals("compute", functions.getLast());
        assertTrue(functions.size() >= 2);
    }

    @Test
    void readsTheIdOfEverySlice() throws Exception {
        assertEquals(List.of(UUID), IosSymbols.uuids(Fixtures.bytes(Fixtures.IOS + "sample.dsym")));
        assertEquals(List.of(FAT_ARM64, FAT_ARM64E), IosSymbols.uuids(Fixtures.bytes(Fixtures.IOS + "sample_fat.dsym")));
    }

    @Test
    void picksTheSliceByItsId() throws Exception {
        for (String uuid : List.of(FAT_ARM64, FAT_ARM64E)) {
            byte[] artifact = build("sample_fat.dsym", uuid).array();
            assertEquals(uuid, new String(artifact, artifact.length - 32, 32, StandardCharsets.US_ASCII));
        }
    }

    @Test
    void fallsBackToTheProcessor() throws Exception {
        assertEquals("leaf", IosSymbols.lookup(build("sample.dsym", "0".repeat(32)), 0x460).getFirst().function());
        byte[] fat = Fixtures.bytes(Fixtures.IOS + "sample_fat.dsym");
        assertThrows(BinaryException.class, () -> IosSymbols.build(fat, "f".repeat(32), "ppc"));
    }

    @Test
    void refusesOtherBytes() {
        for (byte[] data : new byte[][] {{}, "no".getBytes(), "not a mach-o at all".getBytes(), new byte[64]}) {
            assertThrows(BinaryException.class, () -> IosSymbols.uuids(data));
            assertThrows(BinaryException.class, () -> IosSymbols.build(data, "", "arm64"));
            assertFalse(IosSymbols.isValid(ByteBuffer.wrap(data)));
            assertEquals(List.of(), IosSymbols.lookup(ByteBuffer.wrap(data), 1));
        }
    }

    /** An upload is anybody's file: damaged ones are refused or read in part, never anything else. */
    @Test
    void survivesDamagedFiles() {
        byte[] file = Fixtures.bytes(Fixtures.IOS + "sample_fat.dsym");
        Random random = new Random(7);
        for (int i = 0; i < 3000; i++) {
            byte[] damaged = i % 10 == 0 ? java.util.Arrays.copyOf(file, random.nextInt(file.length)) : file.clone();
            for (int change = 0; change < 1 + i % 8 && damaged.length > 0; change++) {
                damaged[random.nextInt(damaged.length)] = (byte) random.nextInt();
            }
            try {
                assertTrue(IosSymbols.isValid(ByteBuffer.wrap(IosSymbols.build(damaged, FAT_ARM64, "arm64"))));
            } catch (BinaryException e) {
                assertFalse(e.getMessage().isEmpty());
            }
        }
    }

    @Test
    void parsesTraces() {
        IosTrace trace = IosTrace.parse(Fixtures.text(Fixtures.IOS + "trace.txt")).orElseThrow();
        assertEquals("arm64", trace.arch());
        assertEquals(4, trace.frames().size());
        assertEquals(new IosFrame(UUID, 0x460, "sample"), trace.frames().getFirst());
        assertEquals("UnknownLib+0x1234", trace.frames().getLast().unresolved());
    }

    /** MetricKit writes the UUID with dashes. */
    @Test
    void parsesTheIdsOfMetricKit() {
        assertEquals(List.of(new IosFrame(UUID, 0x460, "sample")), IosTrace.parse(
                "WatchdogTermination: x\nos: ios arch: arm64e\n#00 2DD71042-1184-32BE-8F92-DD4E3D3FE24A 0x460 sample")
                .orElseThrow().frames());
        assertTrue(IosTrace.parse("#00 2DD71042-1184-32BE-8F92-DD4E3D3FE24A-0000 0x460 sample").isEmpty());
        assertTrue(IosTrace.parse("#00 abs 00000001131eca6b _kDartIsolateSnapshotInstructions+0x141e6b").isEmpty());
        assertTrue(IosTrace.parse("just some text\nat foo (bar.js:1:2)").isEmpty());
    }
}
