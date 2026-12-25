package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.telemetry.AiCallsResponse;
import com.tracewayapp.traceway.dto.telemetry.AiTraceDetailResponse;
import com.tracewayapp.traceway.dto.telemetry.AiTraceResponse;
import com.tracewayapp.traceway.dto.telemetry.ListRequest;
import com.tracewayapp.traceway.dto.telemetry.RootListRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.telemetry.AiTrace;
import com.tracewayapp.traceway.models.telemetry.AiTraceStats;
import com.tracewayapp.traceway.models.telemetry.AiTraceSummary;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.SpanGraph;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.AiReads;
import com.tracewayapp.traceway.repositories.telemetry.SpanGraphs;
import com.tracewayapp.traceway.repositories.telemetry.SpanLookup;
import com.tracewayapp.traceway.repositories.telemetry.TelemetryReadException;
import com.tracewayapp.traceway.storage.ObjectStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/** The LLM calls of a project, by trace name and one by one. */
@Service
public class AiTraceService {
    private final AiReads aiReads;
    private final SpanGraphs spanGraphs;
    private final ObjectStore objectStore;

    AiTraceService(AiReads aiReads, SpanGraphs spanGraphs, ObjectStore objectStore) {
        this.aiReads = aiReads;
        this.spanGraphs = spanGraphs;
        this.objectStore = objectStore;
    }

    public Page<AiTraceStats> grouped(UUID projectId, RootListRequest request) {
        ListRequest list = request.list();
        return aiReads.grouped(list.window(projectId), request.filter(), list.page(), list.order());
    }

    /** The calls of one trace name, and all of them added up. */
    public AiCallsResponse calls(UUID projectId, String traceName, ListRequest request) {
        Window window = request.window(projectId);
        PageResponse<AiTraceResponse> page = PageResponse.of(
                aiReads.ofTraceName(window, traceName, request.page(), request.order()).map(AiTraceResponse::of),
                request.pagination());
        return new AiCallsResponse(page.data(), summary(window, traceName), page.pagination());
    }

    /** Null when it cannot be read, which the list can do without. */
    private @Nullable AiTraceSummary summary(Window window, String traceName) {
        try {
            return aiReads.stats(window, traceName);
        } catch (TelemetryReadException e) {
            Log.errorOnSpan("failed to load the stats of AI trace " + traceName, e);
            return null;
        }
    }

    public AiTraceDetailResponse get(UUID projectId, UUID id, @Nullable Instant recordedAt) {
        AiTrace call = Lookup.near(recordedAt, at -> aiReads.find(projectId, id, at))
                .orElseThrow(() -> ApiException.notFound("AI trace not found"));
        SpanGraph graph = spanGraphs.under(SpanLookup.under(projectId, call.traceId(), call.spanId(), call.recordedAt()));
        return new AiTraceDetailResponse(graph.status(), graph.spans(), AiTraceResponse.of(call),
                conversation(call.storageKey()));
    }

    private @Nullable RawJson conversation(String key) {
        if (key.isEmpty()) {
            return null;
        }
        try {
            String text = new String(objectStore.read(key), StandardCharsets.UTF_8);
            return text.isEmpty() ? null : new RawJson(text);
        } catch (IOException e) {
            Log.error("failed to read AI trace conversation (key=" + key + ")", e);
            return null;
        }
    }
}
