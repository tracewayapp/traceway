package com.tracewayapp.traceway.services.profiling;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.models.telemetry.Profile;
import com.tracewayapp.traceway.models.telemetry.ProfileSample;
import com.tracewayapp.traceway.models.telemetry.ProfileStack;
import com.tracewayapp.traceway.services.profiling.DecodedProfile.Sample;
import com.tracewayapp.traceway.services.profiling.DecodedProfile.SampleType;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The scenarios of {@code rows_test.go} and {@code archive_test.go}. */
class ProfileRowsTest {
    private static final UUID PROJECT = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Instant START = Instant.ofEpochSecond(1_700_000_000);
    private static final DecodedProfile.Meta META = new DecodedProfile.Meta("checkout", "pod-a", "1.2.3", START, START.plusSeconds(30));
    private static final CallStack WORK = CallStack.rootFirst(List.of("main.main", "main.work"));
    private static final SampleType ALLOC = new SampleType("alloc_space", "bytes");
    private static final SampleType INUSE = new SampleType("inuse_space", "bytes");

    @Test
    void eachTypeIsAProfileOfItsOwn() {
        Map<String, String> labels = Map.of("endpoint", "/x");
        ProfileRows rows = ProfileRows.of(PROJECT, List.of(new DecodedProfile(META, List.of(WORK),
                List.of(new Sample(ALLOC, WORK.hash(), labels, 4096), new Sample(INUSE, WORK.hash(), Map.of(), 2048),
                        new Sample(ALLOC, WORK.hash(), Map.of(), 4)))));

        assertEquals(List.of(new ProfileStack(PROJECT, "checkout", WORK.hash(), WORK.frames(), META.end())), rows.stacks());
        Profile alloc = rows.profiles().getFirst();
        Profile inuse = rows.profiles().getLast();
        assertNotEquals(alloc.id(), inuse.id());
        assertEquals(List.of(new Profile(alloc.id(), PROJECT, START, Duration.ofSeconds(30), "checkout", "alloc_space", "bytes", false,
                        2, 4100, "pod-a", "1.2.3", ""),
                new Profile(inuse.id(), PROJECT, START, Duration.ofSeconds(30), "checkout", "inuse_space", "bytes", true,
                        1, 2048, "pod-a", "1.2.3", "")), rows.profiles());
        assertEquals(new ProfileSample(PROJECT, alloc.id(), "checkout", "alloc_space", "bytes", false, START, META.end(), WORK.hash(),
                4096, labels, "pod-a", "1.2.3"), rows.samples().getFirst());
        assertEquals(List.of(alloc.id(), alloc.id(), inuse.id()), rows.samples().stream().map(ProfileSample::profileId).toList());
    }

    @Test
    void profilesOfOneUploadStayApart() {
        DecodedProfile decoded = new DecodedProfile(META, List.of(WORK), List.of(new Sample(ALLOC, WORK.hash(), Map.of(), 1)));
        ProfileRows rows = ProfileRows.of(PROJECT, List.of(decoded, decoded));
        assertEquals(2, rows.profiles().stream().map(Profile::id).distinct().count());
    }

    @Test
    void allProfilesOfAnUploadPointAtItsArchive() {
        ProfileRows rows = ProfileRows.of(PROJECT, List.of(new DecodedProfile(META, List.of(WORK),
                List.of(new Sample(ALLOC, WORK.hash(), Map.of(), 1), new Sample(INUSE, WORK.hash(), Map.of(), 1)))));
        assertEquals(List.of("key", "key"), rows.archivedAs("key").profiles().stream().map(Profile::storageKey).toList());
    }

    @Test
    void theArchiveIsSortedByUtcDay() {
        assertEquals("profiles/" + PROJECT + "/20260616/22222222-2222-2222-2222-222222222222.pprof",
                ProfileArchive.key(PROJECT, UUID.fromString("22222222-2222-2222-2222-222222222222"),
                        Instant.parse("2026-06-16T23:30:00Z")));
    }

    @ParameterizedTest
    @CsvSource({"true, true", "1, true", "TRUE, true", "'', false", "false, false", "0, false", "nonsense, false"})
    void theArchiveIsOffUnlessAskedFor(String setting, boolean enabled) {
        assertEquals(enabled, new ProfileArchive(null, new Config(Storage.SQLITE, _ -> setting)).enabled());
    }

    @Test
    void theHashIsFnvOfTheFrames() {
        assertTrue(WORK.hash() != CallStack.rootFirst(List.of("main.mainmain.work")).hash());
        assertFalse(WORK.isEmpty());
    }
}
