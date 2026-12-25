package com.tracewayapp.traceway.services.ingest.otlp;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.util.Strings;
import io.opentelemetry.proto.common.v1.KeyValue;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import tools.jackson.core.JacksonException;

/** The tools a model call asked for. {@code names} are distinct, in the order first seen, and hold no commas. */
record ToolCalls(long count, List<String> names) {
    private static final int MAX_NAMES = 50;

    private record Named(String name) {}

    private record Call(Named function) {}

    private record ChatMessage(@JsonProperty("tool_calls") List<Call> toolCalls) {}

    private record Choice(ChatMessage message) {}

    private record Part(String type, String name) {}

    /** An OpenAI chat completion ({@code choices}) or an Anthropic response ({@code content}). */
    private record Completion(List<Choice> choices, List<Part> content) {}

    private record OutputMessage(List<Part> parts) {}

    /** Reads the completion payload, else the attributes of an {@code execute_tool} span. */
    static ToolCalls of(List<KeyValue> attributes, String output) {
        ToolCalls calls = collect(output.isEmpty() ? List.of() : requested(output));
        if (calls.count() == 0 && Attributes.string(attributes, "gen_ai.operation.name").equals("execute_tool")) {
            return collect(List.of(Attributes.string(attributes, "gen_ai.tool.name")));
        }
        return calls;
    }

    private static ToolCalls collect(List<String> requested) {
        Set<String> names = new LinkedHashSet<>();
        for (String raw : requested) {
            String name = Strings.trimSpace(raw.replace(",", ""));
            if (!name.isEmpty() && names.size() < MAX_NAMES) {
                names.add(name);
            }
        }
        return new ToolCalls(requested.size(), List.copyOf(names));
    }

    private static List<String> requested(String output) {
        List<String> names = new ArrayList<>();
        try {
            Completion completion = Json.decode(output, Completion.class);
            if (completion == null) {
                return names;
            }
            for (Choice choice : present(completion.choices())) {
                if (choice.message() == null || choice.message().toolCalls() == null) {
                    continue;
                }
                for (Call call : choice.message().toolCalls()) {
                    names.add(call == null || call.function() == null ? "" : call.function().name());
                }
            }
            present(completion.content()).stream().filter(part -> part.type().equals("tool_use"))
                    .forEach(part -> names.add(part.name()));
            return names;
        } catch (JacksonException e) {
            // Not an object of either shape: an array of OpenTelemetry output messages, or something without tool calls.
        }
        try {
            for (OutputMessage message : present(Arrays.asList(Json.decode(output, OutputMessage[].class)))) {
                present(message.parts()).stream()
                        .filter(part -> part.type().equals("tool_call") || part.type().equals("tool_use"))
                        .forEach(part -> names.add(part.name()));
            }
        } catch (JacksonException e) {
            names.clear();
        }
        return names;
    }

    /** A JSON null in a list holds no call. */
    private static <T> List<T> present(List<T> items) {
        return items == null ? List.of() : items.stream().filter(Objects::nonNull).toList();
    }
}
