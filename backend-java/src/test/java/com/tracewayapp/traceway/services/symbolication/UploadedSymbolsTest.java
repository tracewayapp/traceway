package com.tracewayapp.traceway.services.symbolication;

import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.services.symbolication.upload.DebugIds;
import com.tracewayapp.traceway.services.symbolication.upload.SymbolKeys;
import com.tracewayapp.traceway.symbolicator.Fixtures;
import com.tracewayapp.traceway.symbolicator.dart.DartSymbols;
import com.tracewayapp.traceway.symbolicator.ios.IosSymbols;
import com.tracewayapp.traceway.symbolicator.sourcemap.SourceMapArtifact;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UploadedSymbolsTest {
    private static final String DEBUG_ID = "85314830-023f-4cf1-a267-535f4e37bb17";
    private static final String TRACE = "Error: boom\nanonymous()\n    minified.js:1:11";
    private static final String RESOLVED = "Error: boom\nabcd()\n    tests/fixtures/simple/original.js:2:10";
    private static final String DART_BUILD = "fe664295997135e7b67b648ba66ca9eb";
    private static final String DART = Fixtures.DART + "flutter-macos-arm64-dart3.10.1/";
    private static final String IOS_UUID = "2dd71042118432be8f92dd4e3d3fe24a";
    private static final String PROGUARD = "11112222-3333-4444-5555-666677778888";

    @TempDir
    Path directory;

    private final MemoryObjects objects = new MemoryObjects();
    private final Project project = new Project(UUID.randomUUID(), "p", "t", "react", 1, Instant.now(), "s", false,
            List.of(), List.of(), List.of(), List.of());
    private UploadedSymbols symbols = inMemory();

    private UploadedSymbols inMemory() {
        return UploadedSymbols.cachedInMemory(100, 64 << 20, () -> objects);
    }

    private UploadedSymbols onDisk() throws IOException {
        return UploadedSymbols.cachedOnDisk(directory, 64 << 20, () -> objects);
    }

    private String key(String name) {
        return SymbolKeys.sourceMap(project.id(), name);
    }

    private void upload(String name, String fixture) {
        objects.data.put(key(name), Fixtures.bytes(Fixtures.JS + fixture));
    }

    private void uploadSimple(String name) {
        upload(name, "simple/minified.js");
        upload(name + ".map", "simple/minified.js.map");
    }

    private void uploadMap(String name, String source) {
        objects.data.put(key(name), ("{\"version\":3,\"sources\":[\"" + source + "\"],\"names\":[],\"mappings\":\"AAAA\"}")
                .getBytes(StandardCharsets.UTF_8));
    }

    private String resolve(String trace) {
        return symbols.resolveJs(project, trace, null);
    }

    private void awaitWarmup() throws InterruptedException {
        for (int i = 0; symbols.stats().warmupBacklog() > 0; i++) {
            assertTrue(i < 1000);
            Thread.sleep(5);
        }
    }

    // ---- source maps ----------------------------------------------------------------------------------------

    @Test
    void resolvesWithTheBundle() {
        uploadSimple("minified.js");
        assertEquals(RESOLVED, resolve(TRACE));
        assertEquals(RESOLVED, resolve(TRACE.replace("minified", "https://cdn.test/a/minified").replace("js:", "js?v=3#x:")));
    }

    @Test
    void keepsTheFunctionWithoutTheBundle() {
        String name = "preact-missing-source-contents.module.js";
        upload(name + ".map", name + ".map");
        assertEquals("Error: boom\nanonymous()\n    ../src/util.js:12:23", resolve("Error: boom\nanonymous()\n    " + name + ":1:133"));
    }

    @Test
    void prefersTheDebugId() {
        uploadSimple(DebugIds.bundleName(DEBUG_ID));
        assertEquals(RESOLVED, symbols.resolveJs(project, TRACE, Map.of("minified.js", DEBUG_ID.toUpperCase())));
        assertEquals(0, objects.reads(key("minified.js.map")));
    }

    @Test
    void fallsBackToTheFileName() {
        uploadSimple("minified.js");
        assertEquals(RESOLVED, symbols.resolveJs(project, TRACE, Map.of("minified.js", DEBUG_ID)));
    }

    @Test
    void resolvesAtMostFiftyFrames() {
        uploadSimple("minified.js");
        String resolved = resolve("Error\n" + "f()\n    minified.js:1:11\n".repeat(60));
        assertEquals(50, resolved.split("original.js:2:10", -1).length - 1);
        assertEquals(10, resolved.split("minified.js:1:11", -1).length - 1);
    }

    @Test
    void readsAMissingMapOnce() {
        String trace = "Error: boom\n    fn()\n    dead.js:1:10\n    fn2()\n    dead.js:1:20";
        assertEquals(trace, resolve(trace));
        assertEquals(trace, resolve(trace));
        assertEquals(1, objects.reads(key("dead.js.map")));
    }

    @Test
    void leavesAFailingStoreAlone() {
        objects.broken = key -> true;
        assertEquals(TRACE, resolve(TRACE));
        int reads = objects.reads();
        assertEquals(TRACE, resolve(TRACE));
        assertEquals(reads, objects.reads());
    }

    @Test
    void anUploadIsUsedAtOnce() {
        String trace = "Error: boom\n    fn()\n    late.js:1:1";
        assertEquals(trace, resolve(trace));
        uploadMap("late.js.map", "a.js");
        symbols.sourceMapStored(project.id(), "late.js.map");
        assertTrue(resolve(trace).endsWith("a.js:1:1"));
    }

    @Test
    void anUploadUnderADebugIdIsUsedAtOnce() {
        Map<String, String> ids = Map.of("minified.js", DEBUG_ID);
        assertEquals(TRACE, symbols.resolveJs(project, TRACE, ids));
        uploadSimple(DebugIds.bundleName(DEBUG_ID));
        symbols.sourceMapStored(project.id(), DebugIds.bundleName(DEBUG_ID));
        assertEquals(RESOLVED, symbols.resolveJs(project, TRACE, ids));
    }

    @Test
    void anUploadReplacesWhatWasBuilt() throws Exception {
        String trace = "Error: boom\n    fn()\n    stable.js:1:1";
        uploadMap("stable.js.map", "a.js");
        assertTrue(resolve(trace).endsWith("a.js:1:1"));
        uploadMap("stable.js.map", "b.js");
        assertTrue(resolve(trace).endsWith("a.js:1:1"));
        symbols.sourceMapsUploaded(project.id(), List.of("stable.js.map"));
        awaitWarmup();
        assertTrue(resolve(trace).endsWith("b.js:1:1"));
    }

    /** An artifact without the names of functions must not be kept because a bundle could not be read. */
    @Test
    void doesNotBuildWithoutABundleItCannotRead() {
        uploadSimple("minified.js");
        objects.broken = key -> key.endsWith(".js");
        assertEquals(TRACE, resolve(TRACE));
        objects.broken = key -> false;
        symbols.sourceMapStored(project.id(), "minified.js.map");
        assertEquals(RESOLVED, resolve(TRACE));
    }

    @Test
    void buildsAheadAndStoresTheArtifact() throws Exception {
        uploadSimple("minified.js");
        symbols.sourceMapsUploaded(project.id(), List.of("minified.js.map", "minified.js"));
        awaitWarmup();
        assertArrayEquals(SourceMapArtifact.build(objects.data.get(key("minified.js.map")), objects.data.get(key("minified.js"))),
                objects.data.get(key("minified.js.tw")));
        assertEquals(1, symbols.stats().builds());
    }

    @Test
    void deletesTheOldArtifactEvenWhenTheNewMapIsBroken() throws Exception {
        objects.data.put(key("minified.js.tw"), "stale".getBytes());
        objects.data.put(key("minified.js.map"), "{not a map".getBytes());
        symbols.sourceMapsUploaded(project.id(), List.of("minified.js.map"));
        awaitWarmup();
        assertFalse(objects.data.containsKey(key("minified.js.tw")));
    }

    @Test
    void usesTheStoredArtifact() throws Exception {
        uploadSimple("minified.js");
        objects.data.put(key("minified.js.tw"), SourceMapArtifact.build(objects.data.remove(key("minified.js.map")),
                objects.data.remove(key("minified.js"))));
        assertEquals(RESOLVED, resolve(TRACE));
        assertEquals(1, symbols.stats().storeHits());
        assertEquals(0, objects.reads(key("minified.js.map")));
    }

    @Test
    void replacesADamagedStoredArtifact() {
        uploadSimple("minified.js");
        objects.data.put(key("minified.js.tw"), "corrupt".getBytes());
        assertEquals(RESOLVED, resolve(TRACE));
        assertTrue(SourceMapArtifact.isValid(ByteBuffer.wrap(objects.data.get(key("minified.js.tw")))));
    }

    @Test
    void doesNotReplaceAnArtifactItCouldNotRead() {
        uploadSimple("minified.js");
        objects.broken = key -> key.endsWith(".tw");
        assertEquals(RESOLVED, resolve(TRACE));
        assertFalse(objects.data.containsKey(key("minified.js.tw")));
    }

    @Test
    void theDiskCacheOutlastsARestart() throws Exception {
        uploadSimple("minified.js");
        symbols = onDisk();
        assertEquals(RESOLVED, resolve(TRACE));
        objects.data.clear();
        symbols = onDisk();
        assertEquals(RESOLVED, resolve(TRACE));
        assertEquals(1, symbols.stats().cache().hits());
        symbols.sourceMapStored(project.id(), "minified.js");
        assertEquals(0, symbols.stats().cache().entries());
        assertEquals(TRACE, resolve(TRACE));
    }

    // ---- symbol files ---------------------------------------------------------------------------------------

    private static List<String> frames(String trace) {
        return trace.lines().filter(line -> line.startsWith("#")).map(line -> line.replaceFirst("^#\\d+\\s+", "")).toList();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resolvesDart(boolean disk) throws Exception {
        symbols = disk ? onDisk() : symbols;
        String raw = Fixtures.text(DART + "trace.txt");
        assertFalse(symbols.resolveDart(project, raw).contains("chargeCard"));
        String key = SymbolKeys.dartSymbols(project.id(), DART_BUILD, "arm64");
        objects.data.put(key, Fixtures.bytes(DART + "app.darwin-arm64.symbols"));
        symbols.dartSymbolsStored(key);
        List<String> expected = Fixtures.lines(Fixtures.text(DART + "expected.txt"));
        assertEquals(expected, frames(symbols.resolveDart(project, raw)));

        assertTrue(DartSymbols.isValid(ByteBuffer.wrap(objects.data.get(SymbolKeys.artifact(key)))));
        objects.data.remove(key);
        symbols = disk ? onDisk() : inMemory();
        assertEquals(expected, frames(symbols.resolveDart(project, raw)));
    }

    /** Without symbols the trace must still be the same for every run of the app, since it is hashed. */
    @Test
    void anUnresolvedDartTraceHasNoAddresses() {
        String raw = Fixtures.text(DART + "trace.txt");
        String shifted = raw.replaceAll("abs [0-9a-fA-F]+", "abs 00000007abcdef00");
        String resolved = symbols.resolveDart(project, raw);
        assertEquals(resolved, symbols.resolveDart(project, shifted));
        assertFalse(resolved.contains("build_id:") || resolved.contains("abs "));
        assertTrue(resolved.contains("_kDartIsolateSnapshotInstructions+"));
    }

    @Test
    void resolvesIos() {
        String raw = Fixtures.text(Fixtures.IOS + "trace.txt");
        String before = symbols.resolveIos(project, raw);
        assertTrue(before.contains("sample+0x460"));
        String key = SymbolKeys.iosSymbols(project.id(), IOS_UUID);
        objects.data.put(key, Fixtures.bytes(Fixtures.IOS + "sample.dsym"));
        assertEquals(before, symbols.resolveIos(project, raw));
        symbols.iosSymbolsStored(key);

        String resolved = symbols.resolveIos(project, raw);
        assertTrue(resolved.startsWith("SampleError: boom"));
        List<String> expected = Fixtures.lines(Fixtures.text(Fixtures.IOS + "expected.txt"));
        assertEquals(expected, frames(resolved));
        assertTrue(IosSymbols.isValid(ByteBuffer.wrap(objects.data.get(SymbolKeys.artifact(key)))));
        objects.data.remove(key);
        symbols = inMemory();
        assertEquals(expected, frames(symbols.resolveIos(project, raw)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resolvesAndroid(boolean disk) throws Exception {
        symbols = disk ? onDisk() : symbols;
        String raw = Fixtures.text(Fixtures.ANDROID + "r8/obfuscated.txt");
        String key = SymbolKeys.androidMapping(project.id(), PROGUARD);
        assertEquals(raw, symbols.resolveAndroid(project, raw, PROGUARD));
        objects.data.put(key, Fixtures.bytes(Fixtures.ANDROID + "r8/mapping.txt"));
        objects.data.put(SymbolKeys.artifact(key), "stale".getBytes());
        symbols.androidMappingStored(key);
        assertFalse(objects.data.containsKey(SymbolKeys.artifact(key)));
        assertEquals(Fixtures.lines(Fixtures.text(Fixtures.ANDROID + "r8/expected.txt")),
                Fixtures.lines(symbols.resolveAndroid(project, raw, PROGUARD)));
        assertEquals(disk, objects.data.containsKey(SymbolKeys.artifact(key)), "only a disk cache stores the built mapping");
        assertEquals(raw, symbols.resolveAndroid(project, raw, ""));
    }

    @Test
    void leavesOtherTracesAlone() {
        String js = "TypeError: boom\n    at foo (app.js:1:2)";
        assertEquals(js, symbols.resolveAndroid(project, js, PROGUARD));
        assertEquals(js, symbols.resolveDart(project, js));
        assertEquals(js, symbols.resolveIos(project, js));
        assertEquals(js, resolve(js));
    }

    @Test
    void aBrokenSymbolFileNeverFailsAnIngest() {
        String raw = Fixtures.text(Fixtures.IOS + "trace.txt");
        objects.data.put(SymbolKeys.iosSymbols(project.id(), IOS_UUID), new byte[100]);
        assertTrue(symbols.resolveIos(project, raw).contains("sample+0x460"));
        assertEquals(1, symbols.stats().cache().failures());
    }
}
