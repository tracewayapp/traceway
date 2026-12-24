package com.tracewayapp.traceway.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.telemetry.model.AiTrace;
import com.tracewayapp.traceway.telemetry.read.AiConversations;
import com.tracewayapp.traceway.telemetry.read.AiReads;
import com.tracewayapp.traceway.telemetry.read.GraphStatus;
import com.tracewayapp.traceway.telemetry.read.NameFilter;
import com.tracewayapp.traceway.telemetry.read.Page;
import com.tracewayapp.traceway.telemetry.read.SortOrder;
import com.tracewayapp.traceway.telemetry.read.Span;
import com.tracewayapp.traceway.telemetry.read.SpanGraph;
import com.tracewayapp.traceway.telemetry.read.SpanGraphs;
import com.tracewayapp.traceway.telemetry.read.SpanLookup;
import com.tracewayapp.traceway.telemetry.read.TelemetryReadException;
import com.tracewayapp.traceway.telemetry.read.Window;
import com.tracewayapp.traceway.util.Pagination;
import com.tracewayapp.traceway.util.Uuids;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/** {@code ai_trace.controller.go}: LLM calls, and the conversations and users they belong to. */
@Singleton
final class AiTraceController {
    /** A stored prompt can hold the whole history of a conversation, so only the first turns get theirs attached. */
    private static final int MAX_PAYLOADS = 200;
    private static final int CONCURRENT_READS = 8;

    private final AiReads aiReads;
    private final ObjectStore objectStore;
    private final SpanGraphs spanGraphs;

    @Inject
    AiTraceController(AiReads aiReads, ObjectStore objectStore, SpanGraphs spanGraphs) {
        this.aiReads = aiReads;
        this.objectStore = objectStore;
        this.spanGraphs = spanGraphs;
    }

    record AiTraceSearchRequest(Instant fromDate, Instant toDate, String orderBy, String sortDirection, Pagination.Body pagination,
                                String search, String rootFilter) {
        AiTraceSearchRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
            pagination = Requests.orInvalid(pagination);
        }
    }

    record AiTraceInstancesRequest(Instant fromDate, Instant toDate, String orderBy, String sortDirection,
                                   Pagination.Body pagination) {
        AiTraceInstancesRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
            pagination = Requests.orInvalid(pagination);
        }
    }

    record AiConversationSearchRequest(Instant fromDate, Instant toDate, String orderBy, String sortDirection,
                                       Pagination.Body pagination, String search, String userId, String model, String toolName,
                                       boolean flaggedOnly) {
        AiConversationSearchRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
            pagination = Requests.orInvalid(pagination);
        }
    }

    record AiConversationDetailRequest(String conversationId, Instant fromDate, Instant toDate) {}

    record AiUserSearchRequest(Instant fromDate, Instant toDate, String orderBy, String sortDirection, Pagination.Body pagination,
                               String search) {
        AiUserSearchRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
            pagination = Requests.orInvalid(pagination);
        }
    }

    record Instances(List<AiTrace> data, AiReads.DetailStats stats, Pagination.Info pagination) {}

    record Detail(GraphStatus spanGraphStatus, @OmitEmpty List<Span> spans, AiTrace aiTrace, @OmitEmpty RawJson conversation) {}

    record Facets(List<String> models, List<String> tools) {}

    record Conversations(List<AiConversations.Stats> data, Pagination.Info pagination, AiConversations.Thresholds thresholds,
                         Facets facets) {}

    record Turn(@JsonUnwrapped AiTrace call, String input, String output) {}

    record Conversation(List<Turn> data, AiConversations.DetailStats stats) {}

    private record Payload(String input, String output) {
        static final Payload NONE = new Payload("", "");
    }

    void grouped(Ctx c) {
        AiTraceSearchRequest request = Requests.bind(c, AiTraceSearchRequest.class);
        if (request == null) {
            return;
        }
        Page.Request page = Requests.page(request.pagination);
        c.json(200, Requests.answer(aiReads.grouped(new Window(AuthContext.projectId(c), request.fromDate, request.toDate),
                new NameFilter(request.search, request.rootFilter, ""), page,
                new SortOrder(request.orderBy, request.sortDirection)), page));
    }

    void ofTraceName(Ctx c) {
        String traceName = Requests.requiredName(c, "traceName");
        AiTraceInstancesRequest request = traceName == null ? null : Requests.bind(c, AiTraceInstancesRequest.class);
        if (request == null) {
            return;
        }
        Window window = new Window(AuthContext.projectId(c), request.fromDate, request.toDate);
        Page.Request page = Requests.page(request.pagination);
        Page<AiTrace> found =
                aiReads.ofTraceName(window, traceName, page, new SortOrder(request.orderBy, request.sortDirection));
        c.json(200, new Instances(found.rows(), orNull(c, () -> aiReads.stats(window, traceName)),
                Requests.pagination(page, found.total())));
    }

    /** For what the page can do without. */
    private static <T> T orNull(Ctx c, Supplier<T> read) {
        try {
            return read.get();
        } catch (TelemetryReadException e) {
            c.error(e);
            return null;
        }
    }

    void detail(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        UUID id = Uuids.parse(c.param("traceId"));
        if (id == null) {
            c.json(400, GoJson.error("Invalid traceId"));
            return;
        }
        Optional<AiTrace> found = Requests.findNear(c, at -> aiReads.find(projectId, id, at));
        if (found.isEmpty()) {
            c.json(404, GoJson.error("AI trace not found"));
            return;
        }
        AiTrace call = found.get();
        SpanGraph graph = spanGraphs.under(SpanLookup.under(projectId, call.traceId(), call.spanId(), call.recordedAt()));
        c.json(200, new Detail(graph.status(), graph.spans(), call, conversation(call.storageKey())));
    }

    private RawJson conversation(String key) {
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

    void conversations(Ctx c) {
        AiConversationSearchRequest request = Requests.bind(c, AiConversationSearchRequest.class);
        if (request == null) {
            return;
        }
        Window window = new Window(AuthContext.projectId(c), request.fromDate, request.toDate);
        Page.Request page = Requests.page(request.pagination);
        AiReads.Conversations found = aiReads.conversations(window, new AiReads.ConversationFilter(request.search,
                request.userId, request.model, request.toolName, request.flaggedOnly), page,
                new SortOrder(request.orderBy, request.sortDirection));
        c.json(200, new Conversations(found.page().rows(), Requests.pagination(page, found.page().total()), found.thresholds(),
                new Facets(orNull(c, () -> aiReads.models(window)), orNull(c, () -> aiReads.toolNames(window)))));
    }

    void conversation(Ctx c) {
        AiConversationDetailRequest request = Requests.bind(c, AiConversationDetailRequest.class);
        if (request == null) {
            return;
        }
        if (request.conversationId.isEmpty()) {
            c.json(400, GoJson.error("conversationId is required"));
            return;
        }
        List<AiTrace> calls = aiReads.ofConversation(AuthContext.projectId(c), request.conversationId, request.fromDate,
                request.toDate);
        if (calls.isEmpty()) {
            c.json(404, GoJson.error("Conversation not found"));
            return;
        }
        c.json(200, new Conversation(turns(calls), AiConversations.detail(calls)));
    }

    private List<Turn> turns(List<AiTrace> calls) {
        try (ExecutorService readers = Executors.newFixedThreadPool(CONCURRENT_READS, Thread.ofVirtual().factory())) {
            List<CompletableFuture<Payload>> payloads = IntStream.range(0, calls.size()).mapToObj(i -> i < MAX_PAYLOADS
                    ? CompletableFuture.supplyAsync(() -> payload(calls.get(i).storageKey()), readers)
                    : CompletableFuture.completedFuture(Payload.NONE)).toList();
            return IntStream.range(0, calls.size())
                    .mapToObj(i -> new Turn(calls.get(i), payloads.get(i).join().input, payloads.get(i).join().output)).toList();
        }
    }

    /** Ingest writes payloads on a best effort, so a turn without one still shows from its row. */
    private Payload payload(String key) {
        if (key.isEmpty()) {
            return Payload.NONE;
        }
        try {
            Payload payload = GoJson.decode(objectStore.read(key), Payload.class);
            return payload == null ? Payload.NONE : payload;
        } catch (IOException e) {
            return Payload.NONE;
        }
    }

    void users(Ctx c) {
        AiUserSearchRequest request = Requests.bind(c, AiUserSearchRequest.class);
        if (request == null) {
            return;
        }
        Page.Request page = Requests.page(request.pagination);
        c.json(200, Requests.answer(aiReads.users(new Window(AuthContext.projectId(c), request.fromDate, request.toDate),
                request.search, page, new SortOrder(request.orderBy, request.sortDirection)), page));
    }
}
