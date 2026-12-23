package com.tracewayapp.traceway.mcp.tools;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.mcp.api.ApiException;
import com.tracewayapp.traceway.mcp.json.JsonReadException;
import com.tracewayapp.traceway.mcp.json.SegmentJson;
import com.tracewayapp.traceway.mcp.schema.Schema;
import com.tracewayapp.traceway.mcp.schema.SchemaValidator;

import java.util.Map;

/** One tool: the JSON {@code tools/list} describes it with, and the code that answers a call. */
public record Tool(Effect.Annotations annotations, String description, Schema inputSchema, String name, Schema outputSchema,
        @JsonIgnore Handler handler) {

    /** Answers a call whose arguments have passed the schema. */
    interface Handler {
        Object answer(ToolCall call, byte[] arguments) throws ToolException, ApiException, JsonReadException;
    }

    interface Body<I> {
        Object answer(ToolCall call, I input) throws ToolException, ApiException;
    }

    /** A tool answering with a record, whose schema clients see. */
    static <I> Tool of(String name, Effect effect, String description, Class<I> input, Class<?> output, Body<I> body) {
        return new Tool(effect.annotations, description, Schema.ofInput(input), name, Schema.ofOutput(output),
                (call, arguments) -> body.answer(call, SegmentJson.decode(arguments, input)));
    }

    /** A tool answering with the API's own JSON object, of any shape. */
    static <I> Tool passThrough(String name, Effect effect, String description, Class<I> input, Body<I> body) {
        return new Tool(effect.annotations, description, Schema.ofInput(input), name, Schema.PASS_THROUGH,
                (call, arguments) -> body.answer(call, SegmentJson.decode(arguments, input)));
    }

    /**
     * The answer as compact JSON with sorted keys, which is both the text and the structured content of the result.
     *
     * @param arguments what the client sent, numbers as {@code JsonNumber}
     */
    public byte[] answer(ToolCall call, Map<String, Object> arguments) throws CallException {
        String problem = SchemaValidator.problem(inputSchema, arguments);
        if (problem != null) {
            throw new CallException("validating \"arguments\": " + problem);
        }
        try {
            byte[] answer = GoJson.encode(handler.answer(call, GoJson.encode(arguments)));
            return GoJson.encode(SegmentJson.read(answer).decodeObject());
        } catch (ToolException e) {
            throw new CallException(e.getMessage());
        } catch (ApiException e) {
            throw new CallException(ToolException.of(e).getMessage());
        } catch (JsonReadException e) {
            throw new CallException(e.getMessage());
        }
    }

    /** A call that failed; the message is the result's text. */
    public static final class CallException extends Exception {
        CallException(String message) {
            super(message, null, false, false);
        }
    }
}
