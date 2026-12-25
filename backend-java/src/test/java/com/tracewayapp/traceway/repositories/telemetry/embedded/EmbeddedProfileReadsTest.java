package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.controllers.OnEmbeddedStores;
import com.tracewayapp.traceway.controllers.TelemetryDatabase;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.Profile;
import com.tracewayapp.traceway.models.telemetry.ProfileDimensions;
import com.tracewayapp.traceway.models.telemetry.ProfileGroup;
import com.tracewayapp.traceway.models.telemetry.ProfileSample;
import com.tracewayapp.traceway.models.telemetry.ProfileSeries;
import com.tracewayapp.traceway.models.telemetry.ProfileStack;
import com.tracewayapp.traceway.models.telemetry.ProfileType;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.models.telemetry.search.ProfileFilter;
import com.tracewayapp.traceway.models.telemetry.search.ProfileRange;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.ProfileReads;
import com.tracewayapp.traceway.repositories.telemetry.ProfileReads.Buckets;
import com.tracewayapp.traceway.repositories.telemetry.ProfileReads.StackValue;
import com.tracewayapp.traceway.repositories.telemetry.ProfileRepository;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The scenarios of the {@code profile_*_test.go} files of the telemetry repositories. */
@OnEmbeddedStores
class EmbeddedProfileReadsTest {
    private static final UUID PROJECT = UUID.randomUUID();
    private static final Instant NOON = Instant.parse("2026-01-01T12:00:00Z");
    private static final Window WINDOW = new Window(PROJECT, NOON.minusSeconds(3600), NOON.plusSeconds(7200));
    private static final Map<String, String> NONE = Map.of();
    /** Hashes are unsigned, so some are negative as a long. */
    private static final long AB = -15;
    private static final long AC = 7;

    private final Storage storage;
    private TelemetryDatabase database;
    private Parts parts;
    private ProfileReads reads;
    private ProfileRepository store;

    EmbeddedProfileReadsTest(Storage storage) {
        this.storage = storage;
    }

    @AfterEach
    void close() {
        database.close();
    }

    @BeforeEach
    void open(@TempDir Path directory) {
        database = new TelemetryDatabase(directory, storage);
        parts = database.parts;
        reads = parts.get(ProfileReads.class);
        store = parts.get(ProfileRepository.class);
        store.insertStacks(List.of(new ProfileStack(PROJECT, "checkout", AB, List.of("a", "b"), NOON),
                new ProfileStack(PROJECT, "checkout", AC, List.of("a", "c"), NOON)));
    }

    private static ProfileSample sample(String type, int minute, long stack, long value, String server, Map<String, String> labels) {
        Instant at = NOON.plus(Duration.ofMinutes(minute));
        return new ProfileSample(PROJECT, UUID.randomUUID(), "checkout", type, "unit", type.startsWith("inuse"), at, at, stack, value,
                labels, server, "v1");
    }

    private static ProfileFilter select(String type, Map<String, String> labels) {
        return new ProfileFilter(new ProfileRange(WINDOW, "checkout", type), type.startsWith("inuse"), labels, "", "");
    }

    private static Profile profile(String service, String type, int minute, long samples, long value) {
        return new Profile(UUID.randomUUID(), PROJECT, NOON.plus(Duration.ofMinutes(minute)), Duration.ofSeconds(30), service, type,
                "unit", false, samples, value, "", "", "");
    }

    @Test
    void groupsProfilesByServiceAndType() {
        store.insertProfiles(List.of(profile("checkout", "cpu", 0, 2, 300), profile("checkout", "cpu", 1, 1, 200),
                profile("checkout", "inuse_space", 0, 3, 9000), profile("Billing", "cpu", 0, 1, 1)));
        Page<ProfileGroup> page = reads.grouped(WINDOW, "", new Page.Request(1, 2), new SortOrder("total_value", ""));
        assertEquals(3, page.total());
        assertEquals(List.of("inuse_space", "cpu"), page.rows().stream().map(ProfileGroup::type).toList());
        ProfileGroup cpu = page.rows().getLast();
        assertEquals(List.of(2L, 3L, 500L), List.of(cpu.profileCount(), cpu.sampleCount(), cpu.totalValue()));
        assertEquals(NOON.plusSeconds(60), cpu.lastSeen());
        // Three hours in sixteen buckets of 675 s; noon falls into the seventh.
        assertEquals(500.0, cpu.sparkline().get(6));
        assertEquals(16, cpu.sparkline().size());
        assertEquals(List.of("Billing"), reads.grouped(WINDOW, "bill", new Page.Request(1, 10), new SortOrder("nope", "asc")).rows()
                .stream().map(ProfileGroup::serviceName).toList());
        assertEquals(List.of(), reads.grouped(WINDOW, "x", new Page.Request(1, 10), new SortOrder("", "")).rows());
    }

    @Test
    void addsUpTheStacksOfACounter() {
        store.insertSamples(List.of(sample("cpu", 0, AB, 200, "pod-a", Map.of("http.route", "/checkout")),
                sample("cpu", 1, AB, 300, "pod-b", Map.of("http.route", "/checkout")),
                sample("cpu", 0, AC, 100, "pod-a", Map.of("http.route", "/cart")), sample("wall", 0, AC, 9, "pod-a", NONE)));
        assertEquals(List.of(new StackValue(List.of("a", "b"), 500), new StackValue(List.of("a", "c"), 100)),
                reads.stacks(select("cpu", NONE)));
        assertEquals(List.of(new StackValue(List.of("a", "b"), 500)), reads.stacks(select("cpu", Map.of("http.route", "/checkout"))));
        assertEquals(List.of(new StackValue(List.of("a", "b"), 300)), reads.stacks(
                new ProfileFilter(new ProfileRange(WINDOW, "checkout", "cpu"), false, NONE, "v1", "pod-b")));
    }

    @Test
    void takesTheLastProfileOfEveryServerOfAGauge() {
        store.insertSamples(List.of(sample("inuse_space", -30, AB, 100, "pod-a", NONE), sample("inuse_space", 0, AB, 300, "pod-a", NONE),
                sample("inuse_space", 0, AB, 300, "pod-a", NONE), sample("inuse_space", -30, AB, 50, "pod-b", NONE)));
        assertEquals(List.of(new StackValue(List.of("a", "b"), 350)), reads.stacks(select("inuse_space", NONE)));
    }

    @Test
    void addsUpACounterAndAveragesAGaugePerInterval() {
        store.insertSamples(List.of(sample("cpu", 5, AB, 100, "", NONE), sample("cpu", 20, AB, 200, "", NONE),
                sample("cpu", 70, AB, 720, "", NONE), sample("inuse_space", 5, AB, 100, "", NONE), sample("inuse_space", 20, AB, 200, "", NONE)));
        Instant one = NOON.plusSeconds(3600);
        assertEquals(List.of(new TimePoint(NOON, 300), new TimePoint(one, 720)), reads.series(select("cpu", NONE), new Buckets(60, false)));
        assertEquals(List.of(new TimePoint(NOON, 300 / 3600.0), new TimePoint(one, 0.2)),
                reads.series(select("cpu", NONE), new Buckets(60, true)));
        assertEquals(List.of(new TimePoint(NOON, 150)), reads.series(select("inuse_space", NONE), new Buckets(60, true)));
        assertEquals(3, reads.series(select("cpu", NONE), new Buckets(0, false)).size());
    }

    @Test
    void breaksASeriesDown() {
        store.insertSamples(List.of(sample("cpu", 0, AB, 1, "pod-a", Map.of("endpoint", "/a")),
                sample("cpu", 0, AB, 5, "pod-b", Map.of("endpoint", "/b")), sample("cpu", 0, AB, 9, "", NONE)));
        Buckets hours = new Buckets(60, false);
        assertEquals(List.of(new ProfileSeries("pod-b", List.of(new TimePoint(NOON, 5))), new ProfileSeries("pod-a", List.of(new TimePoint(NOON, 1)))),
                reads.breakdown(select("cpu", NONE), hours, "server_name", 0));
        assertEquals(List.of(new ProfileSeries("/b", List.of(new TimePoint(NOON, 5)))),
                reads.breakdown(select("cpu", NONE), hours, "label:endpoint", 1));
        assertEquals("unsupported breakdown dimension: value", assertThrows(IllegalArgumentException.class,
                () -> reads.breakdown(select("cpu", NONE), hours, "value", 0)).getMessage());
    }

    @Test
    void discoversTypesDimensionsAndLabels() {
        store.insertSamples(List.of(sample("cpu", 0, AB, 1, "pod-b", Map.of("endpoint", "/b", "http.route", "GET /cart")),
                sample("cpu", 0, AB, 1, "pod-a", Map.of("endpoint", "/a", "region", "us")), sample("cpu", 0, AB, 1, "", Map.of("endpoint", "")),
                sample("cpu", -120, AB, 1, "old", Map.of("endpoint", "/before")), sample("inuse_space", 0, AB, 1, "other", NONE)));
        ProfileRange cpu = new ProfileRange(WINDOW, "checkout", "cpu");
        assertEquals(List.of(new ProfileType("cpu", "unit", false), new ProfileType("inuse_space", "unit", true)),
                reads.types(WINDOW, "checkout"));
        assertEquals(new ProfileDimensions(List.of("v1"), List.of("pod-a", "pod-b")), reads.dimensions(cpu));
        assertEquals(Map.of("endpoint", List.of("/a", "/b"), "http.route", List.of("GET /cart")),
                reads.labels(cpu, List.of("endpoint", "http.route", "tenant")));
    }

    @Test
    void capsTheValuesOfALabel() {
        store.insertSamples(IntStream.range(0, ProfileReads.MAX_LABEL_VALUES + 50)
                .mapToObj(i -> sample("cpu", 0, AB, 1, "", Map.of("endpoint", "/e" + i))).toList());
        assertEquals(ProfileReads.MAX_LABEL_VALUES,
                reads.labels(new ProfileRange(WINDOW, "checkout", "cpu"), List.of("endpoint")).get("endpoint").size());
    }

    @Test
    void aStackSeenAgainStaysOneRow() {
        store.insertStacks(List.of(new ProfileStack(PROJECT, "checkout", AB, List.of("a", "b"), NOON.plusSeconds(60))));
        store.insertSamples(List.of(sample("cpu", 0, AB, 5, "", NONE)));
        assertEquals(List.of(new StackValue(List.of("a", "b"), 5)), reads.stacks(select("cpu", NONE)));
    }
}
