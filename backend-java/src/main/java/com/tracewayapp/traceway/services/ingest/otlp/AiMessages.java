package com.tracewayapp.traceway.services.ingest.otlp;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.json.OmitEmpty;
import io.opentelemetry.proto.common.v1.AnyValue;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Rebuilds a conversation from OpenInference's flattened attributes ({@code llm.input_messages.0.message.role}) in the
 * message format of the OpenTelemetry GenAI conventions.
 */
final class AiMessages {
    private AiMessages() {}

    private record Part(
            String type,
            @OmitEmpty String content,
            @OmitEmpty String uri,
            @OmitEmpty String modality,
            @OmitEmpty String id,
            @OmitEmpty String name,
            @OmitEmpty String arguments,
            @JsonInclude(JsonInclude.Include.NON_NULL) Object response) {
        static Part text(String content) {
            return new Part("text", content, "", "", "", "", "", null);
        }

        static Part image(String uri) {
            return new Part("uri", "", uri, "image", "", "", "", null);
        }

        static Part toolResponse(String id, Object response) {
            return new Part("tool_call_response", "", "", "", id, "", "", response);
        }
    }

    private record Message(String role, List<Part> parts) {}

    private static final class ToolCall {
        private String id = "";
        private String name = "";
        private String arguments = "";

        Part toPart() {
            return new Part("tool_call", "", "", "", id, name, arguments, null);
        }
    }

    /** Indices come from the sender and can be sparse or very large, so only the ones present are kept. */
    private static final class IndexedMessage {
        private String role = "";
        private String content = "";
        private String toolCallId = "";
        private final Map<Long, Part> contents = new TreeMap<>();
        private final Map<Long, ToolCall> calls = new TreeMap<>();

        void set(String field, String value) {
            switch (field) {
                case "role" -> role = value;
                case "content" -> content = value;
                case "tool_call_id" -> toolCallId = value;
                default -> {
                    Indexed item = Indexed.parse(field.substring(field.indexOf('.') + 1));
                    if (item == null) {
                        return;
                    }
                    if (field.startsWith("tool_calls.")) {
                        setCall(item, value);
                    } else if (field.startsWith("contents.")) {
                        setContent(item, value);
                    }
                }
            }
        }

        private void setCall(Indexed item, String value) {
            switch (item.field()) {
                case "tool_call.function.name" -> call(item).name = value;
                case "tool_call.function.arguments" -> call(item).arguments = value;
                case "tool_call.id" -> call(item).id = value;
                default -> { }
            }
        }

        private ToolCall call(Indexed item) {
            return calls.computeIfAbsent(item.index(), index -> new ToolCall());
        }

        private void setContent(Indexed item, String value) {
            switch (item.field()) {
                case "message_content.text" -> contents.put(item.index(), Part.text(value));
                case "message_content.image.image.url" -> contents.put(item.index(), Part.image(value));
                default -> { }
            }
        }

        List<Part> parts() {
            List<Part> parts = new ArrayList<>(contents.values());
            if (!content.isEmpty() && contents.isEmpty()) {
                parts.add(Part.text(content));
            }
            if (role.equals("tool") && !toolCallId.isEmpty()) {
                Object response = content;
                if (!contents.isEmpty()) {
                    response = parts.size() == 1 && parts.getFirst().type().equals("text") ? parts.getFirst().content() : parts;
                }
                parts = new ArrayList<>(List.of(Part.toolResponse(toolCallId, response)));
            }
            for (ToolCall call : calls.values()) {
                parts.add(call.toPart());
            }
            return parts;
        }
    }

    /** The {@code 3.rest} of a flattened key. */
    private record Indexed(long index, String field) {
        static Indexed parse(String text) {
            int dot = text.indexOf('.');
            if (dot <= 0) {
                return null;
            }
            try {
                long index = Long.parseLong(text, 0, dot, 10);
                return index < 0 ? null : new Indexed(index, text.substring(dot + 1));
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }

    /** The messages under a prefix such as {@code llm.input_messages.} as JSON, or "" when there are none. */
    static String fromOpenInference(Map<String, AnyValue> attributes, String prefix) {
        Map<Long, IndexedMessage> indexed = new TreeMap<>();
        attributes.forEach((key, value) -> {
            Indexed item = key.startsWith(prefix) ? Indexed.parse(key.substring(prefix.length())) : null;
            if (item != null && item.field().startsWith("message.")) {
                indexed.computeIfAbsent(item.index(), index -> new IndexedMessage())
                        .set(item.field().substring("message.".length()), value.getStringValue());
            }
        });
        List<Message> messages = new ArrayList<>();
        for (IndexedMessage message : indexed.values()) {
            List<Part> parts = message.parts();
            if (!parts.isEmpty() && !message.role.isEmpty()) {
                messages.add(new Message(message.role, parts));
            }
        }
        return messages.isEmpty() ? "" : Json.encodeString(messages);
    }
}
