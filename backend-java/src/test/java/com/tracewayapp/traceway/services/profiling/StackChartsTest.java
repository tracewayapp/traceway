package com.tracewayapp.traceway.services.profiling;

import com.tracewayapp.traceway.dto.telemetry.FlameGraphResponse;
import com.tracewayapp.traceway.dto.telemetry.ProfileFunctionResponse;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.repositories.telemetry.ProfileReads.StackValue;
import com.tracewayapp.traceway.services.profiling.pprof.PprofProfile;
import com.tracewayapp.traceway.services.profiling.pprof.PprofReader;
import com.tracewayapp.traceway.services.profiling.pprof.PprofWriter;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The scenarios of {@code profile_flamegraph_test.go}, {@code profile_topfunctions_test.go} and {@code profile_pprof_export_test.go}. */
class StackChartsTest {
    private static StackValue stack(long value, String... frames) {
        return new StackValue(List.of(frames), value);
    }

    @Test
    void foldsSharedStarts() {
        assertEquals("{\"name\":\"root\",\"value\":25,\"self\":0,\"children\":[{\"name\":\"a\",\"value\":25,\"self\":3,\"children\":["
                        + "{\"name\":\"c\",\"value\":12,\"self\":12},{\"name\":\"b\",\"value\":10,\"self\":10}]}]}",
                Json.encodeString(FlameGraph.fold(List.of(stack(3, "a"), stack(10, "a", "b"), stack(12, "a", "c")))));
    }

    @Test
    void theLargestChildComesFirst() {
        assertEquals(List.of("b", "c", "a", "d"), FlameGraph.fold(List.of(stack(1, "d"), stack(1, "a"), stack(5, "b"), stack(3, "c")))
                .children().stream().map(FlameGraphResponse::name).toList());
    }

    @Test
    void cutsTheGraphOff() {
        FlameGraphResponse node = FlameGraph.fold(List.of(new StackValue(Collections.nCopies(300, "f"), 1)));
        int depth = 0;
        while (!node.children().isEmpty()) {
            node = node.children().getFirst();
            depth++;
        }
        assertEquals(256, depth);
        assertEquals(1, node.self());
        FlameGraphResponse wide = FlameGraph.fold(IntStream.range(0, 60_010).mapToObj(i -> stack(1, "f" + i)).toList());
        assertEquals(60_000, wide.children().size());
        assertEquals(60_010, wide.value());
    }

    @Test
    void countsAFunctionOncePerStack() {
        assertEquals(List.of(new ProfileFunctionResponse("leaf", 100, 100, 100, 100),
                new ProfileFunctionResponse("main", 0, 100, 0, 100), new ProfileFunctionResponse("recurse", 0, 100, 0, 100)),
                TopFunctions.of(List.of(stack(100, "main", "recurse", "recurse", "leaf")), 10));
    }

    @Test
    void listsTheFunctionsThatCountTheMostThemselves() {
        assertEquals(List.of(new ProfileFunctionResponse("query", 300, 300, 75, 75),
                new ProfileFunctionResponse("checkout", 100, 400, 25, 100)),
                TopFunctions.of(List.of(stack(300, "main", "checkout", "query"), stack(100, "main", "checkout")), 2));
    }

    @Test
    void theDownloadReadsBack() throws Exception {
        PprofProfile profile = PprofReader.read(PprofWriter.write("lock", "nanoseconds",
                List.of(stack(300, "main", "serve", "query", "read"), stack(100, "main", "read"), stack(9))));
        assertEquals(List.of(new PprofProfile.SampleType("lock", "nanoseconds")), profile.sampleTypes());
        assertEquals(List.of(List.of("read", "query", "serve", "main"), List.of("read", "main")), profile.samples().stream()
                .map(sample -> sample.stack().stream().map(location -> location.functions().getFirst()).toList()).toList());
        assertEquals(List.of(300L, 100L), profile.samples().stream().map(sample -> sample.values()[0]).toList());
    }

    @Test
    void theDownloadAlwaysNamesItsType() throws Exception {
        assertEquals(List.of(new PprofProfile.SampleType("samples", "count")),
                PprofReader.read(PprofWriter.write("", "", List.of(stack(1, "a")))).sampleTypes());
    }
}
