package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.telemetry.AiConversationListRequest;
import com.tracewayapp.traceway.dto.telemetry.AiConversationListResponse;
import com.tracewayapp.traceway.dto.telemetry.AiConversationRequest;
import com.tracewayapp.traceway.dto.telemetry.AiConversationResponse;
import com.tracewayapp.traceway.dto.telemetry.AiConversationResponse.Turn;
import com.tracewayapp.traceway.dto.telemetry.AiTraceResponse;
import com.tracewayapp.traceway.dto.telemetry.ListRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.models.telemetry.AiConversationStats;
import com.tracewayapp.traceway.models.telemetry.AiConversationSummary;
import com.tracewayapp.traceway.models.telemetry.AiTrace;
import com.tracewayapp.traceway.models.telemetry.AiUserStats;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.AiReads;
import com.tracewayapp.traceway.repositories.telemetry.TelemetryReadException;
import com.tracewayapp.traceway.storage.ObjectStore;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;

/** The conversations LLM calls belong to, and the users who had them. */
@Service
public class AiConversationService {
    /** A stored prompt can hold the whole history of a conversation, so only the first turns get theirs attached. */
    private static final int MAX_PAYLOADS = 200;
    private static final int CONCURRENT_READS = 8;

    private final AiReads aiReads;
    private final ObjectStore objectStore;

    AiConversationService(AiReads aiReads, ObjectStore objectStore) {
        this.aiReads = aiReads;
        this.objectStore = objectStore;
    }

    private record Payload(String input, String output) {
        static final Payload NONE = new Payload("", "");
    }

    public AiConversationListResponse list(UUID projectId, AiConversationListRequest request) {
        ListRequest list = request.list();
        Window window = list.window(projectId);
        AiReads.Conversations found = aiReads.conversations(window, request.filter(), list.page(), list.order());
        PageResponse<AiConversationStats> page = PageResponse.of(found.page(), list.pagination());
        return new AiConversationListResponse(page.data(), page.pagination(), found.thresholds(),
                new AiConversationListResponse.Facets(facet("models", () -> aiReads.models(window)),
                        facet("tools", () -> aiReads.toolNames(window))));
    }

    /** Null when it cannot be read, which the list can do without. */
    private static @Nullable List<String> facet(String name, Supplier<@Nullable List<String>> read) {
        try {
            return read.get();
        } catch (TelemetryReadException e) {
            Log.errorOnSpan("failed to load the " + name + " of AI conversations", e);
            return null;
        }
    }

    public AiConversationResponse get(UUID projectId, AiConversationRequest request) {
        if (request.conversationId().isEmpty()) {
            throw ApiException.badRequest("conversationId is required");
        }
        List<AiTrace> calls = aiReads.ofConversation(projectId, request.conversationId(), request.fromDate(), request.toDate());
        if (calls.isEmpty()) {
            throw ApiException.notFound("Conversation not found");
        }
        return new AiConversationResponse(turns(calls), AiConversationSummary.of(calls));
    }

    private List<Turn> turns(List<AiTrace> calls) {
        try (ExecutorService readers = Executors.newFixedThreadPool(CONCURRENT_READS, Thread.ofVirtual().factory())) {
            List<CompletableFuture<Payload>> payloads = IntStream.range(0, calls.size()).mapToObj(i -> i < MAX_PAYLOADS
                    ? CompletableFuture.supplyAsync(() -> payload(calls.get(i).storageKey()), readers)
                    : CompletableFuture.completedFuture(Payload.NONE)).toList();
            return IntStream.range(0, calls.size()).mapToObj(i -> turn(calls.get(i), payloads.get(i).join())).toList();
        }
    }

    private static Turn turn(AiTrace call, Payload payload) {
        return new Turn(AiTraceResponse.of(call), payload.input, payload.output);
    }

    /** Ingest writes payloads on a best effort, so a turn without one still shows from its row. */
    private Payload payload(String key) {
        if (key.isEmpty()) {
            return Payload.NONE;
        }
        try {
            Payload payload = Json.decode(objectStore.read(key), Payload.class);
            return payload == null ? Payload.NONE : payload;
        } catch (IOException | JacksonException e) {
            return Payload.NONE;
        }
    }

    public Page<AiUserStats> users(UUID projectId, ListRequest request) {
        return aiReads.users(request.window(projectId), request.search(), request.page(), request.order());
    }
}
