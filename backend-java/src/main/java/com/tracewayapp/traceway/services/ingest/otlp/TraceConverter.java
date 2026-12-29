package com.tracewayapp.traceway.services.ingest.otlp;

import com.google.protobuf.ByteString;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.telemetry.AiTrace;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.models.telemetry.Task;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import com.tracewayapp.traceway.repositories.telemetry.SpanContext;
import com.tracewayapp.traceway.repositories.telemetry.SpanTimes;
import com.tracewayapp.traceway.repositories.telemetry.SpanWrite;
import com.tracewayapp.traceway.services.contentflag.FlagMatcher;
import com.tracewayapp.traceway.services.ingest.ClientSide;
import com.tracewayapp.traceway.services.ingest.hash.ExceptionHash;
import com.tracewayapp.traceway.services.ingest.otlp.SpanClassifier.Entity;
import com.tracewayapp.traceway.symbolicator.Symbolicator;
import com.tracewayapp.traceway.util.Uuids;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.trace.v1.ScopeSpans;
import io.opentelemetry.proto.trace.v1.Span;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/** Turns a trace export into the stored spans and the requests, tasks, AI calls and exceptions read from them. */
final class TraceConverter {
    /** Spans that the SDK records about itself are no requests. */
    static final String COLLECTION_SOURCE = "traceway.collection.source";

    private record Entry(Span span, SpanContext context, String scopeName) {}

    private record SpanId(ByteString traceId, ByteString spanId) {}

    private final Symbolicator symbolicator;
    private final Project project;
    private final boolean clientSide;
    private final FlagMatcher flagMatcher;
    private final Instant ingestedAt = Instant.now();

    private final List<SpanWrite> spans = new ArrayList<>();
    private final List<Endpoint> endpoints = new ArrayList<>();
    private final List<Task> tasks = new ArrayList<>();
    private final List<ExceptionStackTrace> exceptions = new ArrayList<>();
    private final List<AiTrace> aiTraces = new ArrayList<>();
    private final List<AiSpan.Conversation> conversations = new ArrayList<>();
    private long invalidSpans;

    private TraceConverter(Symbolicator symbolicator, Project project) {
        this.symbolicator = symbolicator;
        this.project = project;
        this.clientSide = ClientSide.is(project);
        // A project that switched every language off is scanned for the default one: Go reads its empty list as none stored.
        List<String> packs = project.aiFlaggedLanguages();
        this.flagMatcher = FlagMatcher.of(packs == null || packs.isEmpty() ? null : packs, project.aiFlaggedTerms());
    }

    static ConvertedTraces convert(Symbolicator symbolicator, Project project, ExportTraceServiceRequest request) {
        TraceConverter converter = new TraceConverter(symbolicator, project);
        request.getResourceSpansList().forEach(converter::add);
        return new ConvertedTraces(converter.spans, converter.endpoints, converter.tasks, converter.exceptions,
                converter.aiTraces, converter.conversations, converter.invalidSpans);
    }

    private void add(ResourceSpans batch) {
        Source source = sourceOf(project, batch.getResource().getAttributesList());
        List<Entry> entries = new ArrayList<>();
        for (ScopeSpans scopeSpans : batch.getScopeSpansList()) {
            SpanContext context = null;
            for (Span span : scopeSpans.getSpansList()) {
                if (!hasValidIds(span)) {
                    invalidSpans++;
                    continue;
                }
                context = context == null ? new SpanContext(batch, scopeSpans) : context;
                entries.add(new Entry(span, context, scopeSpans.getScope().getName()));
            }
        }
        boolean promotes = !clientSide && !isBrowserSdk(source);
        UnaryOperator<Span> parentOf = parentIn(entries);
        for (Entry entry : entries) {
            add(source, entry, promotes, parentOf);
        }
    }

    static boolean isBrowserSdk(Source source) {
        return Attributes.string(source.resource(), "traceway.sdk.name").equals("@tracewayapp/frontend");
    }

    static Source sourceOf(Project project, List<KeyValue> resource) {
        Source source = Source.of(project, resource);
        String scriptVersion = Attributes.string(resource, "cloudflare.script_version.id");
        int dash = scriptVersion.lastIndexOf('-');
        return source.appVersion().isEmpty() && dash >= 0 ? source.withAppVersion(scriptVersion.substring(dash + 1)) : source;
    }

    private static boolean hasValidIds(Span span) {
        int parentSize = span.getParentSpanId().size();
        return isId(span.getTraceId(), 16) && isId(span.getSpanId(), 8) && (parentSize == 0 || parentSize == 8);
    }

    static boolean isId(ByteString id, int size) {
        if (id.size() != size) {
            return false;
        }
        for (int i = 0; i < size; i++) {
            if (id.byteAt(i) != 0) {
                return true;
            }
        }
        return false;
    }

    /** Looks parents up in the batch. Only nested HTTP server spans ask, so the index is built on the first call. */
    private static UnaryOperator<Span> parentIn(List<Entry> entries) {
        Map<SpanId, Span> index = new HashMap<>();
        return span -> {
            if (index.isEmpty()) {
                entries.forEach(entry ->
                        index.put(new SpanId(entry.span().getTraceId(), entry.span().getSpanId()), entry.span()));
            }
            return index.get(new SpanId(span.getTraceId(), span.getParentSpanId()));
        };
    }

    private void add(Source source, Entry entry, boolean promotes, UnaryOperator<Span> parentOf) {
        Span span = entry.span();
        SpanFacts facts = SpanFacts.of(source, span, ingestedAt);
        spans.add(new SpanWrite(project.id(), facts.traceId(), facts.spanId(), facts.parentSpanId(), span.getName(),
                SpanTimes.toInstant(span.getStartTimeUnixNano()), facts.duration(), span.getKindValue(),
                span.getStatus().getCodeValue(), source.serviceName(), entry.scopeName(), null, span, entry.context()));

        Entity entity = promotes
                && !Attributes.string(span.getAttributesList(), COLLECTION_SOURCE).equals("diagnostic")
                ? SpanClassifier.classify(span, parentOf) : Entity.NONE;
        if (entity == Entity.NONE && !SpanClassifier.carriesException(span)) {
            return;
        }
        Map<String, String> scalars = Attributes.scalars(span.getAttributesList());
        if (scalars != null) {
            // The exception's own row has the trace.
            scalars.remove(ExceptionAttributes.STACK_TRACE);
            AttributeText.normalize(scalars);
        }
        switch (entity) {
            case ENDPOINT -> endpoints.add(HttpSpan.read(facts, span, scalars));
            case TASK -> tasks.add(new Task(facts.id(), project.id(), span.getName(), facts.duration(), facts.recordedAt(), "",
                    scalars, source.appVersion(), source.serviceName(), facts.traceId(), facts.spanId(), facts.parentSpanId(),
                    facts.isRoot()));
            case AI_TRACE -> {
                AiSpan.Result call = AiSpan.read(facts, span, scalars, flagMatcher);
                aiTraces.add(call.trace());
                if (call.conversation() != null) {
                    conversations.add(call.conversation());
                }
            }
            case NONE -> { }
        }
        addExceptions(facts, entry, entity, scalars);
    }

    private void addExceptions(SpanFacts facts, Entry entry, Entity entity, Map<String, String> scalars) {
        Span span = entry.span();
        boolean recorded = false;
        for (Span.Event event : span.getEventsList()) {
            if (event.getName().equals("exception")) {
                recorded = true;
                exceptions.add(exception(facts, entry, entity, scalars, event.getAttributesList(), event.getTimeUnixNano()));
            }
        }
        if (!recorded && SpanClassifier.hasException(span.getAttributesList())) {
            exceptions.add(exception(facts, entry, entity, scalars, span.getAttributesList(), span.getStartTimeUnixNano()));
        }
    }

    private ExceptionStackTrace exception(SpanFacts facts, Entry entry, Entity entity, Map<String, String> scalars,
            List<KeyValue> own, long time) {
        Source source = facts.source();
        List<KeyValue> onSpan = entry.span().getAttributesList();
        String trace = source.symbolicateJs(symbolicator, StackTraces.of(own), entry.scopeName(),
                ExceptionAttributes.debugIds(own, onSpan, source.resource()));
        trace = source.symbolicateIos(symbolicator, source.symbolicateDart(symbolicator, source
                .symbolicateAndroid(symbolicator, trace)));

        Map<String, String> attributes = scalars;
        if (clientSide) {
            attributes = ExceptionAttributes.merged(source.resource(), scalars);
        }
        if (source.isJs() || source.isAndroid()) {
            attributes = attributes == null ? new HashMap<>() : new HashMap<>(attributes);
            attributes.put(ExceptionAttributes.SDK_LANGUAGE, source.language());
        }
        // How the backend's own CaptureMessage marks a message.
        boolean isMessage = Attributes.isTrue(own, "traceway.is_message");
        // The kind is stored only when this span says it. An exception further down the request finds its entity on read.
        return new ExceptionStackTrace(ExceptionAttributes.exceptionId(own, Uuids::random), project.id(), facts.traceId(),
                facts.spanId(), entity.traceType(), ExceptionHash.of(trace, isMessage), trace,
                SpanTimes.isStorable(time) ? SpanTimes.toInstant(time) : Instant.now(), attributes, source.appVersion(),
                source.serviceName(), isMessage, ExceptionAttributes.sessionId(own, onSpan, source.resource()));
    }
}
