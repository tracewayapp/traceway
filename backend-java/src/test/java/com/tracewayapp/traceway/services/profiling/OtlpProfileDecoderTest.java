package com.tracewayapp.traceway.services.profiling;

import com.tracewayapp.traceway.services.profiling.DecodedProfile.SampleType;
import io.opentelemetry.proto.collector.profiles.v1development.ExportProfilesServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.profiles.v1development.Function;
import io.opentelemetry.proto.profiles.v1development.KeyValueAndUnit;
import io.opentelemetry.proto.profiles.v1development.Line;
import io.opentelemetry.proto.profiles.v1development.Location;
import io.opentelemetry.proto.profiles.v1development.Profile;
import io.opentelemetry.proto.profiles.v1development.ProfilesDictionary;
import io.opentelemetry.proto.profiles.v1development.ResourceProfiles;
import io.opentelemetry.proto.profiles.v1development.Sample;
import io.opentelemetry.proto.profiles.v1development.ScopeProfiles;
import io.opentelemetry.proto.profiles.v1development.Stack;
import io.opentelemetry.proto.profiles.v1development.ValueType;
import io.opentelemetry.proto.resource.v1.Resource;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static com.tracewayapp.traceway.services.profiling.PprofDecoderTest.context;
import static com.tracewayapp.traceway.services.profiling.PprofDecoderTest.hash;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** The scenarios of {@code otlp_decoder_test.go}. */
class OtlpProfileDecoderTest {
    private static final long START = 1_700_000_000_000_000_000L;
    private static final List<String> WORK = List.of("main.main", "main.work");

    private final List<String> strings = new ArrayList<>(List.of(""));
    private final ProfilesDictionary.Builder dictionary = ProfilesDictionary.newBuilder()
            .addFunctionTable(Function.getDefaultInstance()).addLocationTable(Location.getDefaultInstance())
            .addStackTable(Stack.getDefaultInstance());
    private final ScopeProfiles.Builder profiles = ScopeProfiles.newBuilder();

    private int text(String value) {
        if (!strings.contains(value)) {
            strings.add(value);
        }
        return strings.indexOf(value);
    }

    private Line line(String function) {
        dictionary.addFunctionTable(Function.newBuilder().setNameStrindex(text(function)));
        return Line.newBuilder().setFunctionIndex(dictionary.getFunctionTableCount() - 1).build();
    }

    private int stack(Location... leafFirst) {
        Stack.Builder stack = Stack.newBuilder();
        for (Location location : leafFirst) {
            dictionary.addLocationTable(location);
            stack.addLocationIndices(dictionary.getLocationTableCount() - 1);
        }
        dictionary.addStackTable(stack);
        return dictionary.getStackTableCount() - 1;
    }

    private int stack(List<String> rootFirst) {
        return stack(rootFirst.reversed().stream().map(name -> Location.newBuilder().addLines(line(name)).build())
                .toArray(Location[]::new));
    }

    private int attribute(String key, AnyValue.Builder value) {
        dictionary.addAttributeTable(KeyValueAndUnit.newBuilder().setKeyStrindex(text(key)).setValue(value));
        return dictionary.getAttributeTableCount() - 1;
    }

    private static Sample.Builder sample(int stack, long value) {
        return Sample.newBuilder().setStackIndex(stack).addValues(value);
    }

    private void profile(String type, String unit, long nanos, long duration, Sample.Builder... samples) {
        Profile.Builder profile = Profile.newBuilder().setTimeUnixNano(nanos).setDurationNano(duration)
                .setSampleType(ValueType.newBuilder().setTypeStrindex(text(type)).setUnitStrindex(text(unit)));
        for (Sample.Builder sample : samples) {
            profile.addSamples(sample);
        }
        profiles.addProfiles(profile);
    }

    private List<DecodedProfile> decode(String service, String... labels) {
        Resource.Builder resource = Resource.newBuilder();
        if (!service.isEmpty()) {
            resource.addAttributes(KeyValue.newBuilder().setKey("service.name").setValue(AnyValue.newBuilder().setStringValue(service)));
        }
        return OtlpProfileDecoder.decode(context(labels), ExportProfilesServiceRequest.newBuilder()
                .setDictionary(dictionary.addAllStringTable(strings))
                .addResourceProfiles(ResourceProfiles.newBuilder().setResource(resource).addScopeProfiles(profiles)).build());
    }

    /** Both formats of one profile give the same rows, so moving from one to the other splits nothing. */
    @Test
    void readsWhatThePprofDecoderReads() throws Exception {
        List<String> idle = List.of("main.main", "main.idle");
        int work = stack(WORK);
        profile("cpu", "nanoseconds", START, 5_000_000_000L, sample(work, 200), sample(stack(idle), 100), sample(work, 100));
        DecodedProfile pprof = PprofDecoder.decode(context(), new PprofFile("cpu", "nanoseconds").time(START, 5_000_000_000L)
                .sample(WORK, Map.of(), 300).sample(idle, Map.of(), 100).bytes());
        assertEquals(List.of(pprof), decode("checkout"));
    }

    @Test
    void eachTypeIsAProfile() {
        int work = stack(WORK);
        profile("inuse_space", "bytes", START, 0, sample(work, 2048));
        profile("lock", "nanoseconds", START, 0, sample(work, 42));
        assertEquals(List.of(new SampleType("inuse_space", "bytes"), new SampleType("lock", "nanoseconds")),
                decode("checkout").stream().map(profile -> profile.samples().getFirst().type()).toList());
    }

    @Test
    void timestampsCountOneEach() {
        profile("cpu", "nanoseconds", START, 0,
                Sample.newBuilder().setStackIndex(stack(WORK)).addTimestampsUnixNano(1).addTimestampsUnixNano(2).addTimestampsUnixNano(3));
        assertEquals(3, decode("checkout").getFirst().samples().getFirst().value());
    }

    @Test
    void anOverflowingDurationIsNone() {
        profile("cpu", "nanoseconds", START, -1, sample(stack(WORK), 1));
        DecodedProfile.Meta meta = decode("checkout").getFirst().meta();
        assertEquals(Duration.ZERO, Duration.between(meta.start(), meta.end()));
    }

    @Test
    void unfoldsInlinedFunctions() {
        int stack = stack(Location.newBuilder().addLines(line("runtime.memmove")).addLines(line("fmt.Printf")).build());
        profile("cpu", "nanoseconds", START, 0, sample(stack, 1));
        assertEquals(List.of("fmt.Printf", "runtime.memmove"), decode("checkout").getFirst().stacks().getFirst().frames());
    }

    @Test
    void takesServiceAndTimeFromTheExportOrTheRequest() {
        int work = stack(WORK);
        profile("cpu", "nanoseconds", START, 30_000_000_000L, sample(work, 1));
        profile("cpu", "nanoseconds", 0, 0, sample(work, 1));
        Instant start = Instant.ofEpochSecond(1_700_000_000);
        assertEquals(List.of(new DecodedProfile.Meta("orders", "pod-abc", "1.2.3", start, start.plusSeconds(30)),
                        new DecodedProfile.Meta("orders", "pod-abc", "1.2.3", PprofDecoderTest.RECEIVED, PprofDecoderTest.RECEIVED)),
                decode("orders").stream().map(DecodedProfile::meta).toList());
    }

    @Test
    void anUnnamedServiceIsTheDefault() {
        profile("cpu", "nanoseconds", START, 0, sample(stack(WORK), 1));
        assertEquals("checkout", decode("").getFirst().meta().service());
    }

    @Test
    void keepsOnlyAllowedTextAttributes() {
        int work = stack(WORK);
        int checkout = attribute("endpoint", AnyValue.newBuilder().setStringValue("/checkout"));
        int cart = attribute("endpoint", AnyValue.newBuilder().setStringValue("/cart"));
        int tenant = attribute("tenant", AnyValue.newBuilder().setStringValue("acme"));
        int request = attribute("request_id", AnyValue.newBuilder().setStringValue("abc"));
        int count = attribute("count", AnyValue.newBuilder().setIntValue(42));
        profile("cpu", "nanoseconds", START, 0,
                sample(work, 300).addAllAttributeIndices(List.of(checkout, tenant, request, count, 99)),
                sample(work, 100).addAttributeIndices(cart), sample(work, 50).addAttributeIndices(checkout).addAttributeIndices(tenant));
        DecodedProfile decoded = decode("checkout", "tenant", "count").getFirst();
        assertEquals(List.of(Map.of("endpoint", "/checkout", "tenant", "acme"), Map.of("endpoint", "/cart")),
                decoded.samples().stream().map(DecodedProfile.Sample::labels).toList());
        assertEquals(List.of(350L, 100L), decoded.samples().stream().map(DecodedProfile.Sample::value).toList());
        assertEquals(1, decoded.stacks().size());
    }

    /** Indexes outside the tables come from the client. */
    @Test
    void skipsWhatPointsNowhere() {
        profile("cpu", "nanoseconds", START, 0, sample(99, 1), sample(-1, 1), sample(0, 1), sample(stack(WORK), 0));
        DecodedProfile decoded = decode("checkout").getFirst();
        assertEquals(List.of(), decoded.samples());
        assertFalse(decoded.stacks().stream().anyMatch(stack -> stack.hash() == hash(WORK)));
    }
}
