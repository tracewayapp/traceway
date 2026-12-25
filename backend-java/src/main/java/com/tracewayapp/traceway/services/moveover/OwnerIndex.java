package com.tracewayapp.traceway.services.moveover;

import com.tracewayapp.traceway.repositories.telemetry.LegacyRepository;
import com.tracewayapp.traceway.util.Uuids;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Every old row an id answers to. An OTel id was a span id, which repeats across traces, and a retried export stored the same
 * row twice, so the owner of a span or an exception is the one recorded nearest to it.
 */
final class OwnerIndex {
    record Owner(String traceId, String spanId, String serverName, Instant recordedAt) {}

    private record Key(UUID projectId, UUID id) {}

    private final Map<Key, List<Owner>> owners = new HashMap<>();

    static OwnerIndex of(LegacyRepository.Owners found) {
        OwnerIndex index = new OwnerIndex();
        for (var row : found.endpoints()) {
            var entity = LegacyMapper.endpoint(row).entity();
            index.add(row.projectId(), row.id(), new Owner(entity.traceId(), entity.spanId(), entity.serverName(), row.recordedAt()));
        }
        for (var row : found.tasks()) {
            var entity = LegacyMapper.task(row).entity();
            index.add(row.projectId(), row.id(), new Owner(entity.traceId(), entity.spanId(), entity.serverName(), row.recordedAt()));
        }
        for (var row : found.aiTraces()) {
            var entity = LegacyMapper.aiTrace(row).entity();
            index.add(row.projectId(), row.id(), new Owner(entity.traceId(), entity.spanId(), entity.serverName(), row.recordedAt()));
        }
        return index;
    }

    void add(UUID projectId, UUID id, Owner owner) {
        owners.computeIfAbsent(new Key(projectId, id), _ -> new ArrayList<>()).add(owner);
    }

    /** Null when no old row has the id. */
    Owner nearest(UUID projectId, UUID id, Instant time) {
        return owners.getOrDefault(new Key(projectId, id == null ? Uuids.NIL : id), List.of()).stream()
                .min(Comparator.comparing(owner -> Duration.between(owner.recordedAt(), time).abs()))
                .orElse(null);
    }
}
