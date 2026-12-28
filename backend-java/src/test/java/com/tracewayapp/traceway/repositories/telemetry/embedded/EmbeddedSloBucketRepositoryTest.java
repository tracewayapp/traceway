package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.controllers.TelemetryDatabase;
import com.tracewayapp.traceway.models.slo.Events;
import com.tracewayapp.traceway.models.telemetry.SliBucket;
import com.tracewayapp.traceway.repositories.telemetry.SloBucketRepository.Slice;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EmbeddedSloBucketRepositoryTest {
    private static final Instant START = Instant.parse("2026-12-01T00:00:00Z");
    private static final UUID PROJECT = UUID.fromString("5b8e1a2f-3c4d-4e5f-8a9b-0c1d2e3f4a5b");
    /** More than one statement takes. */
    private static final int SLICES = 1_201;

    @ParameterizedTest
    @EnumSource(value = Storage.class, names = {"SQLITE", "DUCKDB"})
    void slicesReplaceStoredOnesAndTheLastOneCounts(Storage storage, @TempDir Path directory) {
        try (TelemetryDatabase databases = new TelemetryDatabase(directory, storage)) {
            EmbeddedSloBucketRepository repository = databases.parts.get(EmbeddedSloBucketRepository.class);
            repository.upsert(IntStream.range(0, SLICES).mapToObj(minute -> slice(minute, 1, 2)).toList(), START);
            assertEquals(new Events(SLICES, 2 * SLICES), sum(repository));

            List<Slice> again = new ArrayList<>(IntStream.range(0, SLICES).mapToObj(minute -> slice(minute, 5, 5)).toList());
            again.add(slice(0, 3, 4));
            repository.upsert(again, START);
            assertEquals(new Events(5 * SLICES - 2, 5 * SLICES - 1), sum(repository));
        }
    }

    private static Slice slice(int minute, long good, long total) {
        return new Slice(PROJECT, 1, new SliBucket(START.plusSeconds(60L * minute), good, total));
    }

    private static Events sum(EmbeddedSloBucketRepository repository) {
        return repository.sum(PROJECT, 1, START, START.plusSeconds(60L * SLICES));
    }
}
