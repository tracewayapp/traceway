package com.tracewayapp.traceway.services.health;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.dto.health.DeepHealthResponse;
import com.tracewayapp.traceway.models.health.ClickHouseHealth;
import com.tracewayapp.traceway.repositories.telemetry.IngestCounters;
import com.tracewayapp.traceway.repositories.telemetry.StorageHealthRepository;
import com.tracewayapp.traceway.services.clientmetrics.ClientMetrics;
import com.tracewayapp.traceway.services.outbox.Outbox;
import com.tracewayapp.traceway.services.slo.SloWorker;
import com.tracewayapp.traceway.services.synthetics.SyntheticsHealth;
import java.util.Map;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/** What operators and the load generator read about the server: its storage and its background workers. */
@Service
public class HealthService {
    private final StorageHealthRepository storageHealthRepository;
    private final SyntheticsHealth syntheticsHealth;
    private final SloWorker sloWorker;
    private final ClientMetrics clientMetrics;
    private final Outbox outbox;
    private final Storage storage;

    HealthService(StorageHealthRepository storageHealthRepository, SyntheticsHealth syntheticsHealth, SloWorker sloWorker,
            ClientMetrics clientMetrics, Outbox outbox, Config config) {
        this.storageHealthRepository = storageHealthRepository;
        this.syntheticsHealth = syntheticsHealth;
        this.sloWorker = sloWorker;
        this.clientMetrics = clientMetrics;
        this.outbox = outbox;
        this.storage = config.storage();
    }

    public DeepHealthResponse read() {
        ClickHouseHealth clickHouse = storageHealthRepository.clickHouse();
        Map<String, Long> dropped = IngestCounters.droppedRows();
        return new DeepHealthResponse(clickHouse.reachable(), clickHouse.uptimeSec(), clickHouse.partsCount(),
                clickHouse.partsByTable(), clickHouse.activeMerges(), clickHouse.longestMergeSec(), clickHouse.errorsRecent(),
                clickHouse.memoryUsageBytes(), clickHouse.memoryTotalBytes(), backend(), dropped,
                dropped.values().stream().mapToLong(Long::longValue).sum(), IngestCounters.insertFailures(),
                IngestCounters.ingestRejections(), IngestCounters.spanTimeFallbacks(), storageHealthRepository.duckDb(),
                part("outbox", outbox::healthSnapshot), part("synthetics", syntheticsHealth::snapshot),
                part("slo", sloWorker::health), clientMetrics.pipeline().snapshot());
    }

    /** False when the telemetry store is a ClickHouse that does not answer; the embedded stores cannot be away. */
    public boolean isUp(DeepHealthResponse health) {
        return storage != Storage.PGCH || health.chReachable();
    }

    /** The main database having a bad moment must not fail the whole answer. */
    private static <T> @Nullable T part(String name, Supplier<T> snapshot) {
        try {
            return snapshot.get();
        } catch (RuntimeException e) {
            Log.error("failed to load " + name + " health", e);
            return null;
        }
    }

    private String backend() {
        return switch (storage) {
            case SQLITE -> "sqlite";
            case DUCKDB -> "duckdb";
            case PGCH -> "clickhouse";
        };
    }
}
