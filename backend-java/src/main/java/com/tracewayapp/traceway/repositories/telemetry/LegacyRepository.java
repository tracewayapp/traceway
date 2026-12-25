package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.moveover.LegacyException;
import com.tracewayapp.traceway.models.moveover.LegacySpan;
import com.tracewayapp.traceway.models.moveover.Slice;
import com.tracewayapp.traceway.models.telemetry.AiTrace;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.models.telemetry.Task;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Reads the tables V2 replaced. Entities come back in their V2 record with the old ids parked in it as they were stored:
 * {@code traceId} holds the old distributed trace id and {@code spanId} the old span id. {@code LegacyMapper} turns them into
 * V2 ids, in one place for every store.
 */
public interface LegacyRepository {
    /** A page of a slice. Without an offset the rows come in any order, which is cheap and enough for a slice that fits. */
    record Page(Slice slice, int limit, Integer offset) {}

    /** Everything an owner id may answer to. */
    record Owners(List<Endpoint> endpoints, List<Task> tasks, List<AiTrace> aiTraces) {}

    /** A row that is already in a V2 table. An id alone is not one: unrelated traces share span ids. */
    record MovedRow(UUID projectId, UUID id, String traceId, String spanId, Instant recordedAt) {}

    record MovedSpan(UUID projectId, String traceId, String spanId) {}

    List<Endpoint> findEndpoints(Page page);

    List<Task> findTasks(Page page);

    List<AiTrace> findAiTraces(Page page);

    List<LegacyException> findExceptions(Page page);

    List<LegacySpan> findSpans(Page page);

    Owners findOwners(Collection<UUID> ids, Slice slice);

    /** The times of the oldest and the newest row; empty for an empty table. */
    Optional<Slice> findBounds(LegacyTable table);

    Set<MovedRow> findMovedRows(LegacyTable table, Collection<UUID> ids, Slice slice);

    Set<MovedSpan> findMovedSpans(Collection<String> traceIds, Slice slice);

    /** A time as the V2 table keeps it, to compare with {@link MovedRow#recordedAt}. */
    default Instant stored(LegacyTable table, Instant time) {
        return time;
    }
}
