package com.tracewayapp.traceway.services.ingest.otlp;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.models.telemetry.AiTrace;
import com.tracewayapp.traceway.services.contentflag.FlagMatcher;
import com.tracewayapp.traceway.util.Uuids;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.trace.v1.Span;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalLong;

/** Reads one LLM call from a span of the GenAI or the OpenInference conventions. */
final class AiSpan {
    /** The columns of the row and the conversation payload: left out of the attributes shown beside them. */
    private static final List<String> STANDARD_PREFIXES = List.of("gen_ai.request.model", "gen_ai.response.model",
            "gen_ai.system", "gen_ai.provider.name", "gen_ai.operation.name", "gen_ai.usage.", "gen_ai.prompt",
            "gen_ai.completion", "gen_ai.input.messages", "gen_ai.output.messages", "gen_ai.response.finish_reason",
            "gen_ai.conversation.id", "gen_ai.tool.", "trace.name", "trace.input", "trace.output", "span.input", "span.output",
            "user.id");

    /** The stored payload of a call, both sides as the sender's text. */
    record Conversation(String storageKey, byte[] content) {}

    /** @param conversation null when the span carries neither side */
    record Result(AiTrace trace, Conversation conversation) {}

    private record Payload(String input, String output) {}

    private final Span span;
    private final Map<String, AnyValue> attributes;

    private AiSpan(Span span) {
        this.span = span;
        this.attributes = HashMap.newHashMap(span.getAttributesCount());
        span.getAttributesList().forEach(attribute -> attributes.put(attribute.getKey(), attribute.getValue()));
    }

    static Result read(SpanFacts facts, Span span, Map<String, String> scalars, FlagMatcher matcher) {
        return new AiSpan(span).toResult(facts, scalars, matcher);
    }

    private Result toResult(SpanFacts facts, Map<String, String> scalars, FlagMatcher matcher) {
        long inputTokens = integer("gen_ai.usage.input_tokens", "gen_ai.usage.prompt_tokens", "llm.token_count.prompt").orElse(0);
        long outputTokens = integer("gen_ai.usage.output_tokens", "gen_ai.usage.completion_tokens",
                "llm.token_count.completion").orElse(0);
        double inputCost = cost("gen_ai.usage.input_cost", "llm.cost.prompt").orElse(0);
        double outputCost = cost("gen_ai.usage.output_cost", "llm.cost.completion").orElse(0);
        String traceName = text("trace.name");

        String input = conversationSide("input", "gen_ai.prompt");
        String output = conversationSide("output", "gen_ai.completion");
        ToolCalls tools = ToolCalls.of(span.getAttributesList(), output);
        List<String> flagged = matcher.scan(input, output);
        String storageKey = "ai-traces/" + facts.projectId() + "/" + facts.id() + ".json";

        AiTrace trace = new AiTrace(facts.id(), facts.projectId(), facts.recordedAt(), facts.duration(),
                span.getStatus().getCodeValue() & 0xff,
                text("gen_ai.request.model", "llm.request.model_name", "llm.model_name"),
                text("gen_ai.response.model", "llm.response.model_name"),
                text("gen_ai.system", "gen_ai.provider.name", "llm.provider", "llm.system"),
                text("gen_ai.operation.name"),
                inputTokens,
                outputTokens,
                integer("gen_ai.usage.total_tokens", "llm.token_count.total").orElse(inputTokens + outputTokens),
                integer("gen_ai.usage.cache_read.input_tokens", "gen_ai.usage.input_tokens.cached",
                        "llm.token_count.prompt_details.cache_read", "llm.token_count.prompt_details.cache_input").orElse(0),
                integer("gen_ai.usage.reasoning.output_tokens", "gen_ai.usage.output_tokens.reasoning",
                        "gen_ai.usage.reasoning_tokens", "llm.token_count.completion_details.reasoning").orElse(0),
                inputCost,
                outputCost,
                cost("gen_ai.usage.total_cost", "llm.cost.total").orElse(inputCost + outputCost),
                traceName.isEmpty() ? span.getName() : traceName,
                text("user.id"),
                finishReason(),
                facts.source().serviceName(),
                facts.source().appVersion(),
                storageKey,
                withoutStandardAttributes(scalars),
                facts.traceId(),
                facts.spanId(),
                facts.parentSpanId(),
                facts.isRoot(),
                conversationId(facts),
                tools.count(),
                tools.names(),
                !flagged.isEmpty(),
                flagged);
        Conversation conversation = input.isEmpty() && output.isEmpty() ? null
                : new Conversation(storageKey, Json.encode(new Payload(input, output)));
        return new Result(trace, conversation);
    }

    private String finishReason() {
        String reason = text("gen_ai.response.finish_reason");
        if (reason.isEmpty()) {
            reason = String.join(",", Attributes.strings(span.getAttributesList(), "gen_ai.response.finish_reasons"));
        }
        return reason.isEmpty() ? text("llm.finish_reason") : reason;
    }

    /**
     * An explicit conversation id, else the session (on the span, or on the resource where browser SDKs put it), else the
     * trace, so a single agent run still groups its calls.
     */
    private String conversationId(SpanFacts facts) {
        List<KeyValue> own = span.getAttributesList();
        String id = Attributes.string(own, "gen_ai.conversation.id");
        if (id.isEmpty()) {
            id = Attributes.firstString("session.id", own, facts.source().resource());
        }
        // The dashed form keeps the fallback compatible with history written before trace ids were stored as hex.
        return id.isEmpty() ? Uuids.parse(facts.traceId()).toString() : id;
    }

    private String conversationSide(String side, String legacyKey) {
        String text = text(legacyKey);
        if (!text.isEmpty()) {
            return text;
        }
        AnyValue messages = attributes.get("gen_ai." + side + ".messages");
        if (messages != null) {
            // SDKs export structured message arrays or a JSON string holding the array.
            text = Attributes.text(messages);
        }
        if (text.isEmpty()) {
            text = text("trace." + side, "span." + side);
        }
        if (text.isEmpty() && text("openinference.span.kind").equals("LLM")) {
            text = AiMessages.fromOpenInference(attributes, "llm." + side + "_messages.");
            return text.isEmpty() ? text(side + ".value") : text;
        }
        return text;
    }

    private static Map<String, String> withoutStandardAttributes(Map<String, String> scalars) {
        if (scalars == null) {
            return null;
        }
        Map<String, String> rest = new HashMap<>(scalars);
        boolean openInference = "LLM".equals(scalars.get("openinference.span.kind"));
        rest.keySet().removeIf(key -> (openInference && isOpenInferenceContent(key))
                || STANDARD_PREFIXES.stream().anyMatch(key::startsWith));
        return rest;
    }

    private static boolean isOpenInferenceContent(String key) {
        return key.equals("input.value") || key.equals("output.value")
                || key.startsWith("llm.input_messages.") || key.startsWith("llm.output_messages.");
    }

    private String text(String... keys) {
        for (String key : keys) {
            AnyValue value = attributes.get(key);
            if (value != null && !value.getStringValue().isEmpty()) {
                return value.getStringValue();
            }
        }
        return "";
    }

    private OptionalLong integer(String... keys) {
        for (String key : keys) {
            AnyValue value = attributes.get(key);
            if (value != null && value.hasIntValue()) {
                return OptionalLong.of(value.getIntValue());
            }
        }
        return OptionalLong.empty();
    }

    private OptionalDouble cost(String... keys) {
        for (String key : keys) {
            AnyValue value = attributes.get(key);
            if (value != null && (value.hasDoubleValue() || value.hasIntValue())) {
                return OptionalDouble.of(value.hasDoubleValue() ? value.getDoubleValue() : value.getIntValue());
            }
        }
        return OptionalDouble.empty();
    }
}
