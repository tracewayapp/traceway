package com.tracewayapp.traceway.services.profiling;

import com.tracewayapp.traceway.services.profiling.DecodedProfile.Sample;
import com.tracewayapp.traceway.services.profiling.DecodedProfile.SampleType;
import com.tracewayapp.traceway.services.profiling.pprof.PprofException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The scenarios of {@code pprof_decoder_test.go}, {@code pprof_labels_test.go} and {@code gauge_test.go}. */
class PprofDecoderTest {
    static final Instant RECEIVED = Instant.ofEpochSecond(1_700_000_100);
    private static final List<String> WORK = List.of("main.main", "main.work");
    private static final List<String> IDLE = List.of("main.main", "main.idle");
    private static final Map<String, String> NONE = Map.of();

    static IngestContext context(String... labels) {
        return new IngestContext("checkout", "pod-abc", "1.2.3", RECEIVED, LabelAllowlist.of(List.of(labels)));
    }

    private static DecodedProfile decode(PprofFile file, String... labels) throws PprofException {
        return PprofDecoder.decode(context(labels), file.bytes());
    }

    static List<Sample> ofType(DecodedProfile profile, String type) {
        return profile.samples().stream().filter(sample -> sample.type().name().equals(type)).toList();
    }

    static long hash(List<String> stack) {
        return CallStack.rootFirst(stack).hash();
    }

    @Test
    void keepsDistinctStacksRootFirst() throws Exception {
        DecodedProfile decoded = decode(PprofFile.cpu().sample(WORK, NONE, 1, 300).sample(IDLE, NONE, 1, 100));
        SampleType cpu = new SampleType("cpu", "nanoseconds");
        assertEquals(List.of(new Sample(cpu, hash(WORK), NONE, 300), new Sample(cpu, hash(IDLE), NONE, 100)), ofType(decoded, "cpu"));
        assertEquals(List.of(WORK, IDLE), decoded.stacks().stream().map(CallStack::frames).toList());
    }

    @Test
    void addsUpTheSameStack() throws Exception {
        DecodedProfile decoded = decode(PprofFile.cpu().sample(WORK, NONE, 1, 200).sample(WORK, NONE, 1, 50));
        assertEquals(List.of(250L), ofType(decoded, "cpu").stream().map(Sample::value).toList());
        assertEquals(1, decoded.stacks().size());
    }

    @Test
    void keepsEveryTypeWithoutItsZeros() throws Exception {
        DecodedProfile decoded = decode(new PprofFile("alloc_space", "bytes", "inuse_space", "bytes")
                .sample(WORK, NONE, 8192, 4096).sample(IDLE, NONE, 8192, 0));
        assertEquals(2, ofType(decoded, "alloc_space").size());
        assertEquals(List.of(new Sample(new SampleType("inuse_space", "bytes"), hash(WORK), NONE, 4096)), ofType(decoded, "inuse_space"));
    }

    @Test
    void unfoldsInlinedFunctions() throws Exception {
        DecodedProfile decoded = decode(PprofFile.cpu().sample(List.of("main.main", "fmt.Printf<runtime.memmove"), NONE, 1, 100));
        assertEquals(List.of("main.main", "fmt.Printf", "runtime.memmove"), decoded.stacks().getFirst().frames());
    }

    @Test
    void takesTheTimeFromTheProfile() throws Exception {
        Instant start = Instant.ofEpochSecond(1_700_000_000);
        assertEquals(new DecodedProfile.Meta("checkout", "pod-abc", "1.2.3", start, start.plusSeconds(5)),
                decode(PprofFile.cpu().sample(WORK, NONE, 1, 1)).meta());
        DecodedProfile.Meta untimed = decode(new PprofFile("cpu", "ns").sample(WORK, NONE, 1)).meta();
        assertEquals(RECEIVED, untimed.start());
        assertEquals(RECEIVED, untimed.end());
    }

    @Test
    void keepsOnlyAllowedTextLabels() throws Exception {
        Map<String, String> labels = Map.of("endpoint", "/x", "tenant", "acme", "request_id", "abc");
        assertEquals(Map.of("endpoint", "/x"),
                ofType(decode(PprofFile.cpu().sample(WORK, labels, 1, 1)), "cpu").getFirst().labels());
        assertEquals(Map.of("endpoint", "/x", "tenant", "acme"),
                ofType(decode(PprofFile.cpu().sample(WORK, labels, 1, 1), "tenant"), "cpu").getFirst().labels());
        assertEquals(NONE, ofType(decode(PprofFile.cpu().numbered(WORK, "request_count", 42, 1, 1), "request_count"), "cpu")
                .getFirst().labels());
    }

    @Test
    void labelsMakeASeriesOfTheirOwn() throws Exception {
        DecodedProfile decoded = decode(PprofFile.cpu().sample(WORK, Map.of("endpoint", "/a"), 1, 100)
                .sample(WORK, Map.of("endpoint", "/b"), 1, 50).sample(WORK, Map.of("endpoint", "/a"), 1, 25));
        assertEquals(List.of(125L, 50L), ofType(decoded, "cpu").stream().map(Sample::value).toList());
        assertEquals(1, decoded.stacks().size());
    }

    @Test
    void refusesGarbage() {
        assertThrows(PprofException.class,
                () -> PprofDecoder.decode(context(), "not a pprof profile".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void theOrderOfFramesIsPartOfTheHash() {
        assertEquals(hash(WORK), hash(List.copyOf(WORK)));
        assertFalse(hash(WORK) == hash(WORK.reversed()));
    }

    @ParameterizedTest
    @CsvSource({"inuse_space, true", "inuse_objects, true", "goroutine, true", "goroutines, true", "threads, true",
            "heap_live, true", "in_use, true", "cpu, false", "alloc_space, false", "alloc_objects, false", "mutex, false",
            "block, false", "lock, false", "wall, false", "samples, false"})
    void tellsMomentsFromSumsByName(String name, boolean gauge) {
        assertEquals(gauge, new SampleType(name, "").isGauge());
    }

    @Test
    void theAllowlistAlwaysHasTheEndpoint() {
        assertEquals(List.of("endpoint", "tenant"), LabelAllowlist.of(List.of(" tenant ", "", "endpoint")).keys());
        assertTrue(LabelAllowlist.of((List<String>) null).allows("endpoint"));
    }
}
